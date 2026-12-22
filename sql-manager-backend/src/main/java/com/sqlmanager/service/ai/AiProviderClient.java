package com.sqlmanager.service.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.HttpRetryException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Single, non-streaming completion. Never use an endpoint or an authorization header from an HTTP request. */
@Component
public class AiProviderClient implements AutoCloseable {
    private static final String INVALID = "AI_PROVIDER_INVALID";
    private static final String UNAVAILABLE = "AI_PROVIDER_UNAVAILABLE";
    private static final String TIMEOUT = "AI_TIMEOUT";
    private static final String BAD_OUTPUT = "AI_INVALID_OUTPUT";
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_TEXT = 32768;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    interface ConnectionFactory {
        HttpURLConnection open(URL endpoint) throws IOException;
    }

    private final ConnectionFactory connections;
    // No queue: a request must not sit around after the caller's approval or deadline has expired.
    private final ThreadPoolExecutor workers = pool("ai-completion");
    private final ThreadPoolExecutor cancellations = pool("ai-disconnect");
    private final Set<HttpURLConnection> active = ConcurrentHashMap.newKeySet();

    public AiProviderClient() {
        this(url -> {
            // URLConnection automatically applies a JVM-wide cookie jar, if present. Do not share it.
            if (CookieHandler.getDefault() != null) { throw new Failure(INVALID); }
            return (HttpURLConnection) url.openConnection();
        });
    }

    AiProviderClient(ConnectionFactory connections) {
        this.connections = connections;
    }

    /** The caller resolves the exact URL/model pair from the deployment catalog and checks the user's policy. */
    public ObjectNode complete(String kind, String endpoint, String model, String apiKey, String system,
                               String content, boolean structured, int maxTokens, int timeoutSeconds) {
        if (Thread.currentThread().isInterrupted()) { throw new IllegalArgumentException(TIMEOUT); }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean ollama = "OLLAMA".equals(kind);
        URL url;
        byte[] body;
        try {
            if ((!ollama && !"OPENAI_COMPATIBLE".equals(kind)) || maxTokens < 1 || maxTokens > 4096
                    || timeoutSeconds < 1 || timeoutSeconds > 60 || !validModel(model)
                    || apiKey == null || apiKey.length() > 8192 || !apiKey.matches("[!-~]*")
                    || system == null || content == null || system.length() > 65536 || content.length() > 65536
                    || content.codePoints().allMatch(AiProviderClient::space)
                    || malformedUnicode(content) || malformedUnicode(system)) {
                throw new Failure(INVALID);
            }
            url = target(endpoint, ollama, !apiKey.isEmpty());
            body = payload(ollama, model, system, content, structured, maxTokens);
            if (body.length > MAX_BYTES) { throw new Failure(INVALID); }
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException(INVALID);
        }

        AtomicReference<HttpURLConnection> current = new AtomicReference<>();
        Future<ObjectNode> future;
        try {
            future = workers.submit(() -> exchange(url, body, apiKey, ollama, structured, maxTokens, deadline, current));
        } catch (RejectedExecutionException e) {
            throw new IllegalArgumentException(UNAVAILABLE);
        }
        try {
            // A socket timeout alone doesn't cover DNS, a blocked upload, or a slow trickle of response bytes.
            return future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException e) {
            future.cancel(true);
            abort(current.get());
            if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); }
            throw new IllegalArgumentException(TIMEOUT);
        } catch (ExecutionException e) {
            // Only locally generated codes cross this boundary. Even suppressed close errors may contain secrets.
            Throwable cause = e.getCause();
            if (cause instanceof SocketTimeoutException) { throw new IllegalArgumentException(TIMEOUT); }
            throw new IllegalArgumentException(cause instanceof Failure ? cause.getMessage() : UNAVAILABLE);
        }
    }

    private static boolean validModel(String model) {
        return model != null && !model.isEmpty() && model.length() <= 256
                && !space(model.charAt(0)) && !space(model.charAt(model.length() - 1))
                && !malformedUnicode(model) && model.chars().noneMatch(Character::isISOControl);
    }

    private static boolean space(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static boolean malformedUnicode(String value) {
        // codePoints combines valid pairs, leaving only orphan surrogates in this range.
        return value.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff);
    }

    private static URL target(String endpoint, boolean ollama, boolean hasKey) throws IOException {
        if (endpoint == null || endpoint.length() > 2048) { throw new Failure(INVALID); }
        URI uri = URI.create(endpoint);
        String path = uri.getRawPath();
        if (!("https".equalsIgnoreCase(uri.getScheme())
                || (ollama && !hasKey && "http".equalsIgnoreCase(uri.getScheme())))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawAuthority().endsWith(":")
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path == null || !path.matches("/[a-zA-Z0-9._~/-]+") || !uri.normalize().equals(uri)
                || path.contains("//") || path.contains("/../") || !path.endsWith(ollama ? "/api/chat" : "/chat/completions")) {
            throw new Failure(INVALID);
        }
        return uri.toURL();
    }

    private static byte[] payload(boolean ollama, String model, String system, String content,
                                  boolean structured, int maxTokens) throws IOException {
        ObjectNode body = JSON.createObjectNode().put("model", model).put("stream", false);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", content);
        if (ollama) {
            body.putObject("options").put("num_predict", maxTokens);
            if (structured) { body.put("format", "json"); }
        } else {
            body.put("max_tokens", maxTokens);
            if (structured) { body.putObject("response_format").put("type", "json_object"); }
        }
        return JSON.writeValueAsBytes(body);
    }

    private ObjectNode exchange(URL url, byte[] body, String key, boolean ollama, boolean structured,
                                int maxTokens, long deadline, AtomicReference<HttpURLConnection> current) throws IOException {
        remainingMillis(deadline);
        HttpURLConnection http = connections.open(url);
        current.set(http);
        active.add(http);
        try {
            int remaining = remainingMillis(deadline);
            http.setConnectTimeout(remaining);
            http.setReadTimeout(remaining);
            http.setUseCaches(false);
            http.setAllowUserInteraction(false);
            http.setInstanceFollowRedirects(false);
            http.setRequestMethod("POST");
            http.setDoOutput(true);
            // JDK 8's default buffered mode can replay POST after an EOF. Never retain a replayable entity.
            http.setFixedLengthStreamingMode(body.length);
            http.setRequestProperty("Connection", "close");
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("Accept-Encoding", "identity");
            http.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (!key.isEmpty()) { http.setRequestProperty("Authorization", "Bearer " + key); }
            remainingMillis(deadline);
            try (OutputStream out = http.getOutputStream()) {
                remainingMillis(deadline);
                out.write(body);
            }
            int status = http.getResponseCode();
            if (status != 200) { throw statusFailure(status); }
            long declared = http.getContentLengthLong();
            String type = http.getContentType();
            String encoding = http.getContentEncoding();
            if (declared > MAX_BYTES || declared == 0 || type == null
                    || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())
                    || (encoding != null && !"identity".equalsIgnoreCase(encoding))) {
                throw new Failure(BAD_OUTPUT);
            }
            byte[] bytes;
            try (InputStream input = http.getInputStream()) {
                bytes = readBounded(input, deadline);
            }
            if (declared >= 0 && bytes.length != declared) { throw new Failure(BAD_OUTPUT); }
            remainingMillis(deadline);
            try {
                String source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                return answer(object(source, ""), ollama, structured, key, maxTokens);
            } catch (IOException | RuntimeException e) {
                throw new Failure(BAD_OUTPUT);
            }
        } catch (HttpRetryException e) {
            throw statusFailure(e.responseCode());
        } finally {
            current.set(null);
            disconnect(http);
        }
    }

    private static Failure statusFailure(int status) {
        switch (status) {
            case 401: case 403: return new Failure("AI_AUTH");
            case 429: return new Failure("AI_RATE_LIMIT");
            case 408: case 504: return new Failure(TIMEOUT);
            case 404: return new Failure("AI_MODEL_UNAVAILABLE");
            default:
                if (status >= 200 && status < 300) { return new Failure(BAD_OUTPUT); }
                return new Failure(status >= 300 && status < 500 ? INVALID : UNAVAILABLE);
        }
    }

    private static int remainingMillis(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) { throw new Failure(TIMEOUT); }
        return (int) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static byte[] readBounded(InputStream input, long deadline) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (true) {
            remainingMillis(deadline);
            int n = input.read(buffer, 0, Math.min(buffer.length, MAX_BYTES + 1 - body.size()));
            if (n == -1) { return body.toByteArray(); }
            if (n == 0 || body.size() + n > MAX_BYTES) { throw new Failure(BAD_OUTPUT); }
            body.write(buffer, 0, n);
        }
    }

    private static JsonNode object(String source, String protectedKey) throws IOException {
        // Jackson 2.13 has no StreamReadConstraints: bound depth before building a tree from an untrusted reply.
        int depth = 0;
        try (JsonParser parser = JSON.createParser(source)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token.isStructStart() && ++depth > 48) { throw new Failure(BAD_OUTPUT); }
                if (token.isStructEnd()) { depth--; }
                if (token.isNumeric() && parser.getTextLength() > 64) { throw new Failure(BAD_OUTPUT); }
                if (token == JsonToken.FIELD_NAME || token == JsonToken.VALUE_STRING) {
                    String value = parser.getText();
                    if (malformedUnicode(value) || (!protectedKey.isEmpty() && value.contains(protectedKey))) {
                        throw new Failure(BAD_OUTPUT);
                    }
                }
            }
        }
        JsonNode value = JSON.readTree(source);
        if (value == null || !value.isObject()) { throw new Failure(BAD_OUTPUT); }
        return value;
    }

    private static ObjectNode answer(JsonNode response, boolean ollama, boolean structured, String key,
                                     int maxTokens) throws IOException {
        if (response.hasNonNull("error")) { throw new Failure(BAD_OUTPUT); }
        JsonNode message, input, output;
        if (ollama) {
            if (!response.path("done").booleanValue() || !"stop".equals(response.path("done_reason").textValue())) {
                throw new Failure(BAD_OUTPUT);
            }
            message = response.path("message");
            input = response.path("prompt_eval_count");
            output = response.path("eval_count");
        } else {
            JsonNode choices = response.path("choices");
            if (!choices.isArray() || choices.size() != 1 || !"stop".equals(choices.path(0).path("finish_reason").textValue())) {
                throw new Failure(BAD_OUTPUT);
            }
            message = choices.path(0).path("message");
            input = response.path("usage").path("prompt_tokens");
            output = response.path("usage").path("completion_tokens");
        }
        String text = message.path("content").textValue();
        if (!"assistant".equals(message.path("role").textValue()) || message.hasNonNull("refusal")
                || message.hasNonNull("tool_calls") || message.hasNonNull("function_call")
                || text == null || text.length() > MAX_TEXT || text.codePoints().allMatch(AiProviderClient::space)
                || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')
                || (!key.isEmpty() && text.contains(key)) || (count(output) && output.intValue() > maxTokens)) {
            throw new Failure(BAD_OUTPUT);
        }
        if (structured) { object(text, key); }
        ObjectNode result = JSON.createObjectNode().put("text", text);
        boolean known = count(input) && count(output);
        ObjectNode usage = result.putObject("usage").put("known", known);
        if (known) { usage.put("inputTokens", input.intValue()).put("outputTokens", output.intValue()); }
        return result;
    }

    private static boolean count(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    private static ThreadPoolExecutor pool(String name) {
        return new ThreadPoolExecutor(0, 8, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private void disconnect(HttpURLConnection http) {
        if (active.remove(http)) {
            try { http.disconnect(); } catch (RuntimeException ignored) { /* Never expose connection details. */ }
        }
    }

    private void abort(HttpURLConnection http) {
        if (http == null) { return; }
        // Some JDK streams synchronize close with a blocking read. Keep disconnect off the caller thread.
        try {
            cancellations.execute(() -> disconnect(http));
        } catch (RejectedExecutionException ignored) {
            // The worker's finally block still owns the connection in this case.
        }
    }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
        active.forEach(this::abort);
        cancellations.shutdown();
    }

    private static final class Failure extends RuntimeException {
        private Failure(String code) { super(code); }
    }
}
