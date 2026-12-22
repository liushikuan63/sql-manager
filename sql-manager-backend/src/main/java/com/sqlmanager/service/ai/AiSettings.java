package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static com.sqlmanager.service.ai.AiCatalog.*;

/** The model store is private: only this boundary may join a user preference to a deployment endpoint. */
@Service
public class AiSettings {
    private final AiCatalog catalog;
    private final AiModelStore store;
    private final AiUsageLedger ledger;

    AiSettings(AiCatalog catalog, AiModelStore store, AiUsageLedger ledger) {
        this.catalog = catalog;
        this.store = store;
        this.ledger = ledger;
    }

    private static ObjectNode publicProfile(ObjectNode privateProfile) {
        ObjectNode result = object();
        for (String field : new String[]{"version", "providerId", "model", "enabled", "keyConfigured", "maxTokens", "timeoutSeconds", "dailyLimit"}) {
            result.set(field, privateProfile.path(field).deepCopy());
        }
        return result;
    }

    public ObjectNode capabilities(long userId) {
        ObjectNode policy = store.policy();
        ObjectNode profile = store.profile(userId);
        JsonNode providers = catalog.describe(policy);
        boolean available = store.available() && providers.size() > 0;
        ObjectNode result = object().put("enabled", policy.path("enabled").asBoolean()).put("available", available)
                .put("policyVersion", policy.path("version").asLong());
        result.set("providers", providers);
        result.set("profile", publicProfile(profile));
        result.putObject("limits").put("maxTokens", policy.path("maxTokens").asInt())
                .put("timeoutSeconds", policy.path("timeoutSeconds").asInt()).put("dailyLimit", policy.path("dailyLimit").asInt())
                .put("allowContext", policy.path("allowContext").asBoolean());
        // Changing the deployment catalog cannot erase committed reservations.
        ObjectNode usage = ledger.usage(userId);
        usage.remove("recent");
        result.set("usage", usage);
        return result;
    }

    public ObjectNode policy() {
        return store.policy().deepCopy().set("providers", catalog.describe(null));
    }

    public synchronized ObjectNode changePolicy(long actor, ObjectNode body) {
        only(body,"version","enabled","localOnly","providerIds","dailyLimit","maxTokens","timeoutSeconds","allowContext");
        number(body, "version", 0, Long.MAX_VALUE);
        boolean enabled = flag(body, "enabled");
        flag(body, "localOnly");
        flag(body, "allowContext");
        limits(body, null);
        require(body.path("providerIds").isArray() && body.get("providerIds").size() <= 32);
        Set<String> ids = new HashSet<>();
        for (JsonNode item : body.get("providerIds")) {
            require(item.isTextual() && ids.add(item.textValue()));
            if (enabled) require(catalog.get(item.textValue()).allowedBy(body));
        }
        require(!enabled || !ids.isEmpty());
        return withAudit(actor, "POLICY", () -> store.savePolicy(body).deepCopy().set("providers", catalog.describe(null)));
    }

    public synchronized ObjectNode save(long actor, ObjectNode input) {
        only(input, "version", "providerId", "model", "apiKey", "enabled", "maxTokens", "timeoutSeconds", "dailyLimit");
        number(input, "version", 0, Long.MAX_VALUE);
        boolean enabled = flag(input, "enabled");
        ObjectNode policy = store.policy();
        AiCatalog.Provider provider = catalog.get(text(input, "providerId", 64));
        if (enabled && !policy.path("enabled").asBoolean()) throw new IllegalArgumentException("AI_DISABLED");
        if (!provider.allowedBy(policy) || !provider.supports(text(input, "model", 256))) throw new IllegalArgumentException("AI_FORBIDDEN");
        limits(input, enabled ? policy : null);
        ObjectNode settings = input.deepCopy().put("providerFingerprint", provider.fingerprint).put("requiresKey", provider.requiresKey);
        if (settings.has("apiKey")) {
            require(settings.path("apiKey").isTextual());
            if (settings.get("apiKey").textValue().isEmpty()) settings.remove("apiKey");
            else require(provider.requiresKey);
        }
        return withAudit(actor, "PROFILE", () -> publicProfile(store.saveProfile(actor, settings)));
    }

    public synchronized ObjectNode revoke(long actor, long version) {
        require(version >= 0);
        return withAudit(actor, "REVOKE", () -> publicProfile(store.revoke(actor, version)));
    }

    // File storage and JDBC cannot be one transaction. Record intent before changing private state,
    // then record completion; never assume an unfinished intent means success.
    private ObjectNode withAudit(long actor, String operation, java.util.function.Supplier<ObjectNode> mutation) {
        String request = UUID.randomUUID().toString();
        ledger.record(actor, "AI_" + operation + "_REQUEST", request);
        ObjectNode result = mutation.get();
        ledger.record(actor, "AI_" + operation + "_DONE", request);
        return result;
    }

    private static void limits(ObjectNode input, ObjectNode policy) {
        number(input, "maxTokens", 1, policy == null ? 4096 : policy.path("maxTokens").asInt());
        number(input, "timeoutSeconds", 1, policy == null ? 60 : policy.path("timeoutSeconds").asInt());
        number(input, "dailyLimit", 1, policy == null ? 1000 : policy.path("dailyLimit").asInt());
    }

    static final class Selection {
        final ObjectNode policy, profile;
        final AiCatalog.Provider provider;
        final String model;
        Selection(ObjectNode policy, ObjectNode profile, AiCatalog.Provider provider) {
            this.policy = policy;
            this.profile = profile;
            this.provider = provider;
            this.model = profile.path("model").asText();
        }
        String binding() {
            return policy.get("version").asText() + ":" + profile.get("version").asText() + ":" + provider.fingerprint;
        }
    }

    synchronized Selection select(long actor) {
        ObjectNode policy = store.policy();
        if (!policy.path("enabled").asBoolean()) throw new IllegalArgumentException("AI_DISABLED");
        if (!store.available() || !catalog.available()) throw new IllegalArgumentException("AI_UNAVAILABLE");
        ObjectNode profile = store.profile(actor);
        if (!profile.path("enabled").asBoolean()) throw new IllegalArgumentException("AI_CONFIG_REQUIRED");
        AiCatalog.Provider provider = catalog.get(profile.path("providerId").asText());
        if (!provider.allowedBy(policy) || !provider.supports(profile.path("model").asText())
                || !provider.fingerprint.equals(profile.path("providerFingerprint").asText())
                || (provider.requiresKey && !profile.path("keyConfigured").asBoolean())) {
            throw new IllegalArgumentException("AI_CONFIG_REQUIRED");
        }
        limits(profile, policy);
        return new Selection(policy, profile, provider);
    }

    synchronized String authorize(long actor, Selection selection, String request, String task) {
        if (!selection.binding().equals(select(actor).binding())) throw new IllegalArgumentException("AI_EXPIRED");
        String apiKey = store.apiKey(actor, selection.profile.get("version").longValue());
        ledger.reserve(actor, request, selection.provider.id, task, selection.profile.get("dailyLimit").intValue());
        return apiKey;
    }
}
