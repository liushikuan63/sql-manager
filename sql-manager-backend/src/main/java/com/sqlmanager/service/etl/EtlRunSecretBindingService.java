package com.sqlmanager.service.etl;

import com.fasterxml.jackson.databind.JsonNode;
import com.sqlmanager.common.security.SecretException;
import com.sqlmanager.service.SecretService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes the immutable run→secret binding rows (EXP-15B v8) inside the run creation transaction.
 *
 * <p>A frozen flow definition may contain fully-qualified secret URIs of the form
 * {@code secret://<uuid>@<version>}. For every unique URI this service resolves the exact immutable
 * version, proves the secret scope is legal for the flow (GLOBAL flow → GLOBAL secret; project flow
 * → same-project secret), and inserts one {@code t_etl_run_secret_binding} row containing the key id
 * and independent HMAC digest — never plaintext or ciphertext. A missing/deleted/wrong-scope secret
 * aborts the whole run transaction.
 */
@Service
public class EtlRunSecretBindingService implements EtlFlowStore.RunInsertListener {

    private static final Pattern SECRET_URI = Pattern.compile(
            "secret://([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})@(\\d{1,19})");

    private final JdbcTemplate jdbc;
    private final SecretService secrets;

    public EtlRunSecretBindingService(JdbcTemplate jdbc, SecretService secrets) {
        this.jdbc = jdbc;
        this.secrets = secrets;
    }

    @Override
    public void afterRunInserted(String runId, String flowId, String versionId, JsonNode snapshot) {
        Map<String, long[]> refs = refs(snapshot);
        if (refs.isEmpty()) return;
        Long projectId = flowProjectId(flowId);
        Set<String> bound = new LinkedHashSet<>();
        for (Map.Entry<String, long[]> ref : refs.entrySet()) {
            String secretId = ref.getKey();
            long versionNo = ref.getValue()[0];
            if (!bound.add(secretId + "@" + versionNo)) continue;
            SecretService.ResolvedSecret resolved = secrets.resolveVersion(secretId, versionNo);
            assertScope(secretId, projectId);
            jdbc.update("INSERT INTO t_etl_run_secret_binding (run_id,ref_kind,resource_id,version_no,"
                            + "key_id,credential_digest,digest_algorithm,created_at)"
                            + " VALUES (?,'SECRET',?,?,?,?,'HMAC-SHA256',CURRENT_TIMESTAMP)",
                    runId, secretId, versionNo, resolved.keyId, resolved.digest);
        }
    }

    /** Scans every textual node; returns UUID → [versionNo, occurrences]. */
    static Map<String, long[]> refs(JsonNode snapshot) {
        Map<String, long[]> result = new LinkedHashMap<>();
        List<JsonNode> stack = new ArrayList<>();
        if (snapshot != null) stack.add(snapshot);
        while (!stack.isEmpty()) {
            JsonNode node = stack.remove(stack.size() - 1);
            if (node == null) continue;
            if (node.isTextual()) {
                Matcher matcher = SECRET_URI.matcher(node.asText());
                while (matcher.find()) {
                    long[] value = result.get(matcher.group(1));
                    if (value == null) {
                        result.put(matcher.group(1), new long[]{Long.parseLong(matcher.group(2)), 1L});
                    } else {
                        value[1]++;
                    }
                }
            } else if (node.isContainerNode()) {
                node.elements().forEachRemaining(stack::add);
            }
        }
        return result;
    }

    private Long flowProjectId(String flowId) {
        List<Long> rows = jdbc.queryForList("SELECT project_id FROM t_etl_flow_project WHERE flow_id=?",
                Long.class, flowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void assertScope(String secretId, Long flowProjectId) {
        List<Object[]> rows = jdbc.query("SELECT scope_type,scope_id FROM t_secret WHERE id=?",
                (rs, index) -> new Object[]{rs.getString(1), rs.getLong(2)}, secretId);
        if (rows.isEmpty()) throw SecretException.notFound();
        String scopeType = (String) rows.get(0)[0];
        long scopeId = ((Number) rows.get(0)[1]).longValue();
        if ("GLOBAL".equals(scopeType)) {
            if (flowProjectId != null) throw SecretException.forbidden();
        } else if (flowProjectId == null || flowProjectId != scopeId) {
            throw SecretException.forbidden();
        }
    }
}
