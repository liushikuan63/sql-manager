package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpRetryException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the public entry point without a listener, DNS, or any real credentials. */
class AiProviderClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OPENAI = "OPENAI_COMPATIBLE";
    private static final String CLOUD = "https://cloud.invalid/compatible-mode/v1/chat/completions";
    private static final String LOCAL = "http://ollama.invalid:11434/api/chat";
    private static final String MODEL = "测试模型:small";
    private static final String SYSTEM = "Only answer in JSON if requested.";
    private static final String CONTENT = "解释 \"a\"\n和 b";
    private static final String KEY = "synthetic-test-marker";
    private static final String OPEN_OK = "{\"choices\":[{\"finish_reason\":\"stop\","
            + "\"message\":{\"role\":\"assistant\",\"content\":\"答复\"}}]}";
    private static final String OLLAMA_OK = "{\"message\":{\"role\":\"assistant\",\"content\":\"答复\"},"
            + "\"done\":true,\"done_reason\":\"stop\"}";

    private final AtomicInteger opens = new AtomicInteger();
    private final Stub http = new Stub();
    private final AiProviderClient client = new AiProviderClient(url -> {
        opens.incrementAndGet();
        http.target = url.toExternalForm();
        return http;
    });

    AiProviderClientTest() throws IOException { }

    @AfterEach
    void shutdown() {
        client.close();
    }

    @Test
    void openAiSendsExactApprovedMessagesAndReturnsOnlyTextAndUsage() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(OPEN_OK);
        response.put("internal", KEY).putObject("usage").put("prompt_tokens", 19).put("completion_tokens", 2);
        http.body(response.toString());
        ObjectNode result = openAi();
        assertEquals(JSON.readTree("{\"text\":\"答复\",\"usage\":{\"known\":true,\"inputTokens\":19,\"outputTokens\":2}}"), result);
        assertEquals(CLOUD, http.target);
        assertEquals("Bearer " + KEY, http.getRequestProperty("Authorization"));
        ObjectNode expected = expectedBody();
        expected.put("max_tokens", 512);
        verifyPost(expected);
    }

    @Test
    void ollamaHttpUsesNoKeyAndItsOwnOptionsAndUsageFields() throws Exception {
        ObjectNode response = (ObjectNode) JSON.readTree(OLLAMA_OK);
        response.put("prompt_eval_count", 0).put("eval_count", 7);
        http.body(response.toString());
        ObjectNode result = ollama();
        assertEquals(JSON.readTree("{\"text\":\"答复\",\"usage\":{\"known\":true,\"inputTokens\":0,\"outputTokens\":7}}"), result);
        assertEquals(LOCAL, http.target);
        assertNull(http.getRequestProperty("Authorization"));
        ObjectNode expected = expectedBody();
        expected.putObject("options").put("num_predict", 512);
        verifyPost(expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void structuredModeUsesProtocolSpecificFieldsAndPreservesJsonText(boolean local) throws Exception {
        String text = "{\"answer\":\"ok\"}";
        http.body((local ? OLLAMA_OK : OPEN_OK).replace("答复", text.replace("\"", "\\\"")));
        String address = local ? "https://self.invalid/api/chat" : CLOUD;
        ObjectNode result = client.complete(local ? "OLLAMA" : OPENAI, address, MODEL, local ? KEY : "",
                SYSTEM, CONTENT, true, 4096, 30);
        assertEquals(JSON.readTree("{\"known\":false}"), result.get("usage"));
        assertEquals(text, result.get("text").textValue());
        assertEquals(local ? "Bearer " + KEY : null, http.getRequestProperty("Authorization"));
        ObjectNode expected = expectedBody();
        if (local) {
            expected.put("format", "json").putObject("options").put("num_predict", 4096);
        } else {
            expected.put("max_tokens", 4096).putObject("response_format").put("type", "json_object");
        }
        verifyPost(expected);
    }

    @ParameterizedTest
    @CsvSource({"401,AI_AUTH", "403,AI_AUTH", "429,AI_RATE_LIMIT", "408,AI_TIMEOUT", "504,AI_TIMEOUT",
            "404,AI_MODEL_UNAVAILABLE", "502,AI_PROVIDER_UNAVAILABLE", "503,AI_PROVIDER_UNAVAILABLE",
            "301,AI_PROVIDER_INVALID", "302,AI_PROVIDER_INVALID", "307,AI_PROVIDER_INVALID", "308,AI_PROVIDER_INVALID",
            "204,AI_INVALID_OUTPUT", "206,AI_INVALID_OUTPUT"})
    void rejectsStatusesWithoutBodyReadsReplaysOrFollowingRedirects(int code, String error) {
        http.status = code;
        http.body(OPEN_OK);
        fails(error, this::openAi);
        assertFalse(http.getInstanceFollowRedirects());
        assertEquals(0, http.inputCalls);
        assertEquals(0, http.errorCalls);
        assertSingleAttempt();
    }

    @Test
    void mapsJdkStreamingAuthChallengeWithoutExposingOrRetryingIt() {
        http.statusFailure = new HttpRetryException(KEY, 401);
        fails("AI_AUTH", this::openAi);
        assertSingleAttempt();
    }

    @Test
    void classifiesReadTimeoutAndDoesNotExposeRequestOrException() {
        http.statusFailure = new SocketTimeoutException(CONTENT + KEY);
        fails("AI_TIMEOUT", this::openAi);
        assertSingleAttempt();
    }

    @Test
    void partialReadWithBrokenTransportNeverProducesAnAnswer() {
        http.input = new InputStream() {
            int offset;
            @Override public int read() throws IOException {
                if (offset == 6) { throw new IOException(KEY); }
                return OPEN_OK.charAt(offset++);
            }
        };
        fails("AI_PROVIDER_UNAVAILABLE", this::openAi);
        assertSingleAttempt();
        assertEquals(1, http.inputCalls);
    }

    @Test
    void absoluteDeadlineCancelsBlockingHeadersAndClosesTheConnection() throws Exception {
        http.holdHeaders = true;
        fails("AI_TIMEOUT", () -> client.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, false, 32, 1));
        assertTrue(http.disconnected.await(3, TimeUnit.SECONDS));
        assertTrue(http.enteredHeaders);
        assertFalse(http.fixtureExpired);
        assertSingleAttempt();
    }

    @Test
    void interruptedCallerCannotStartANewRequest() {
        Thread.currentThread().interrupt();
        try {
            fails("AI_TIMEOUT", this::openAi);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(0, opens.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aSecondRequestUsesNeitherTheFirstCredentialNorItsFailure() throws Exception {
        Stub second = new Stub();
        second.body(OLLAMA_OK);
        http.status = 429;
        try (AiProviderClient shared = new AiProviderClient(url -> opens.getAndIncrement() == 0 ? http : second)) {
            fails("AI_RATE_LIMIT", () -> shared.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, false, 32, 30));
            assertSingleAttempt();
            ObjectNode result = shared.complete("OLLAMA", LOCAL, MODEL, "", SYSTEM, CONTENT, false, 32, 30);
            assertEquals("答复", result.path("text").asText());
            assertEquals(2, opens.get());
            assertEquals(1, second.outputCalls);
            assertEquals("Bearer " + KEY, http.getRequestProperty("Authorization"));
            assertNull(second.getRequestProperty("Authorization"));
            assertEquals(0, second.disconnected.getCount());
        }
    }

    @Test
    void shutdownPreventsNewWork() {
        client.close();
        fails("AI_PROVIDER_UNAVAILABLE", this::openAi);
        assertEquals(0, opens.get());
    }

    @Test
    void rejectsUnsafeTargetsAndBadParametersBeforeOpeningAnyConnection() {
        for (String endpoint : Arrays.asList(null, "", "not a URL", "https:///chat/completions",
                CLOUD.replace("https:", "http:"), CLOUD + "?foo", CLOUD + "#part", CLOUD + "/extra",
                CLOUD.replace("cloud", "user@cloud"), CLOUD.replace("/v1/", "/../"), CLOUD.replace("/v1/", "//"),
                CLOUD.replace("/v1/", "/%2e%2e/"), CLOUD.replace(".invalid", ".invalid:70000"),
                "https://cloud.invalid", "https://cloud.invalid/api/chat", "file:///chat/completions")) {
            fails("AI_PROVIDER_INVALID", () -> client.complete(OPENAI, endpoint, MODEL, "", SYSTEM, CONTENT, false, 12, 2));
        }
        fails("AI_PROVIDER_INVALID", () -> client.complete("OLLAMA", LOCAL, MODEL, KEY, SYSTEM, CONTENT, false, 12, 2));
        fails("AI_PROVIDER_INVALID", () -> client.complete("OLLAMA", CLOUD, MODEL, "", SYSTEM, CONTENT, false, 12, 2));
        fails("AI_PROVIDER_INVALID", () -> client.complete("OTHER", CLOUD, MODEL, KEY, SYSTEM, CONTENT, false, 12, 2));
        for (String key : Arrays.asList(" ", "a\rb", "a\nb", KEY + "\r\nX-Other: x", "Bearer " + KEY)) {
            fails("AI_PROVIDER_INVALID", () -> client.complete(OPENAI, CLOUD, MODEL, key, SYSTEM, CONTENT, false, 12, 2));
        }
        for (String model : Arrays.asList(null, "", " m", "m\u3000", "a\nb", repeat('a', 257))) {
            fails("AI_PROVIDER_INVALID", () -> client.complete(OPENAI, CLOUD, model, KEY, SYSTEM, CONTENT, false, 12, 2));
        }
        for (int[] limits : new int[][] {{0, 1}, {4097, 1}, {1, 0}, {1, 61}}) {
            fails("AI_PROVIDER_INVALID", () -> client.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, false, limits[0], limits[1]));
        }
        assertEquals(0, opens.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"length", "content_filter", "tool_calls", "function_call", "", "unknown"})
    void rejectsOpenAiTruncationAndNonTextFinishReasons(String reason) {
        http.body(OPEN_OK.replace("stop", reason));
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertSingleAttempt();
    }

    @Test
    void rejectsMalformedAmbiguousAndUnsafeResponses() {
        for (String body : Arrays.asList("", "{}", OPEN_OK.substring(0, OPEN_OK.length() - 1), OPEN_OK + " {}",
                OPEN_OK.replace("\"stop\"", "null"), OPEN_OK.replace("\"stop\"", "\"length\",\"finish_reason\":\"stop\""),
                OPEN_OK.replace("assistant", "user"), OPEN_OK.replace("答复", "  \t "), OPEN_OK.replace("答复", KEY),
                OPEN_OK.replace("答复", "\\u0000"), OPEN_OK.replace("\"答复\"", "123"),
                OPEN_OK.replace("\"content\"", "\"tool_calls\":[{}],\"content\""),
                OPEN_OK.replace("\"content\"", "\"refusal\":\"no\",\"content\""),
                OPEN_OK.replace("\"choices\"", "\"error\":{\"message\":\"" + KEY + "\"},\"choices\""),
                OPEN_OK.replace("\"choices\"", "\"extra\":" + repeat('[', 2000) + "0" + repeat(']', 2000) + ",\"choices\""))) {
            http.body(body);
            fails("AI_INVALID_OUTPUT", this::openAi);
        }
    }

    @Test
    void ollamaIncompleteStoppedEarlyAndToolResponsesAreNotAnswers() {
        for (String body : Arrays.asList(OLLAMA_OK.replace("true", "false"), OLLAMA_OK.replace("true", "\"true\""),
                OLLAMA_OK.replace("stop", "length"), OLLAMA_OK.replace("\"content\"", "\"tool_calls\":[{}],\"content\""),
                OLLAMA_OK + "\n" + OLLAMA_OK)) {
            http.body(body);
            fails("AI_INVALID_OUTPUT", this::ollama);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/event-stream", "text/html", "application/x-ndjson", "application/jsonp"})
    void rejectsNonJsonTransportsEvenWithOneValidMessage(String mediaType) {
        http.mediaType = mediaType;
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertEquals(0, http.inputCalls);
        assertSingleAttempt();
    }

    @Test
    void rejectsEncodedResponseAndOutputClaimingMoreTokensThanApproved() {
        http.encoding = "gzip";
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertEquals(0, http.inputCalls);
        http.encoding = "identity";
        http.body(OLLAMA_OK.replace("\"done\"", "\"eval_count\":513,\"done\""));
        fails("AI_INVALID_OUTPUT", this::ollama);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\u3000", "\\ud800", "\\udffe"})
    void rejectsBlankOrMalformedUnicodeText(String escaped) {
        http.body(OPEN_OK.replace("答复", escaped));
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertSingleAttempt();
    }

    @Test
    void refusesCredentialEchoAfterStructuredJsonDecoding() throws IOException {
        String hidden = "{\"answer\":\"\\u0073" + KEY.substring(1) + "\"}";
        assertEquals(KEY, JSON.readTree(hidden).get("answer").asText());
        assertFalse(hidden.contains(KEY));
        http.body(OPEN_OK.replace("\"答复\"", JSON.writeValueAsString(hidden)));
        fails("AI_INVALID_OUTPUT", () -> client.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, true, 512, 30));
        assertSingleAttempt();
    }

    @Test
    void structuredOutputMustBeOneCompleteObject() {
        for (String text : Arrays.asList("plain text", "[]", "{}{}", "{", "{\"a\":1,\"a\":2}")) {
            http.body(OPEN_OK.replace("答复", text.replace("\"", "\\\"")));
            fails("AI_INVALID_OUTPUT", () -> client.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, true, 512, 30));
        }
    }

    @Test
    void incompleteAndInvalidUsageNeverTurnsIntoZeroCost() {
        for (String values : Arrays.asList("\"prompt_tokens\":20", "\"prompt_tokens\":-2,\"completion_tokens\":0",
                "\"prompt_tokens\":\"4\",\"completion_tokens\":1", "\"prompt_tokens\":9000000000,\"completion_tokens\":1")) {
            http.body(OPEN_OK.replace("\"choices\"", "\"usage\":{" + values + "},\"choices\""));
            assertEquals(JSON.createObjectNode().put("known", false), openAi().get("usage"));
        }
    }

    @Test
    void enforcesDecodedTextLimitWithoutSilentlyTrimming() {
        String exact = repeat('测', 32768);
        http.body(OPEN_OK.replace("答复", exact));
        assertEquals(exact, openAi().path("text").textValue());
        http.body(OPEN_OK.replace("答复", exact + "1"));
        fails("AI_INVALID_OUTPUT", this::openAi);
    }

    @Test
    void hugeDeclaredResponseIsRejectedBeforeReading() {
        http.length = 262145;
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertEquals(0, http.inputCalls);
        assertSingleAttempt();
    }

    @Test
    void unadvertisedResponseIsBoundedEvenWhenExtraBytesAreWhitespace() {
        byte[] body = (OPEN_OK + repeat(' ', 600000)).getBytes(UTF_8);
        ByteArrayInputStream input = new ByteArrayInputStream(body);
        http.input = input;
        fails("AI_INVALID_OUTPUT", this::openAi);
        assertTrue(body.length - input.available() <= 262145);
        assertSingleAttempt();
    }

    @Test
    void rejectsEarlyEofEvenForSyntacticallyValidOutputAndRejectsInvalidUtf8() {
        http.length = OPEN_OK.getBytes(UTF_8).length + 1;
        fails("AI_INVALID_OUTPUT", this::openAi);
        http.length = -1;
        byte[] bytes = OPEN_OK.replace("答复", "!").getBytes(UTF_8);
        bytes[OPEN_OK.indexOf("答复")] = (byte) 0xff;
        http.input = new ByteArrayInputStream(bytes);
        fails("AI_INVALID_OUTPUT", this::openAi);
    }

    private ObjectNode openAi() {
        return client.complete(OPENAI, CLOUD, MODEL, KEY, SYSTEM, CONTENT, false, 512, 30);
    }

    private ObjectNode ollama() {
        return client.complete("OLLAMA", LOCAL, MODEL, "", SYSTEM, CONTENT, false, 512, 30);
    }

    private ObjectNode expectedBody() {
        ObjectNode expected = JSON.createObjectNode().put("model", MODEL).put("stream", false);
        expected.putArray("messages").addObject().put("role", "system").put("content", SYSTEM);
        expected.withArray("messages").addObject().put("role", "user").put("content", CONTENT);
        return expected;
    }

    private void verifyPost(ObjectNode expected) throws IOException {
        assertSingleAttempt();
        assertEquals("POST", http.getRequestMethod());
        assertTrue(http.getDoOutput());
        assertFalse(http.getUseCaches());
        assertFalse(http.getInstanceFollowRedirects());
        assertTrue(http.getReadTimeout() > 0 && http.getReadTimeout() <= 30000);
        assertTrue(http.getConnectTimeout() > 0 && http.getConnectTimeout() <= 30000);
        assertTrue(http.getRequestProperty("Content-Type").startsWith("application/json"));
        assertNull(http.getRequestProperty("Cookie"));
        assertEquals(http.sent.size(), http.fixedBytes());
        assertEquals(expected, JSON.readTree(http.sent.toByteArray()));
        assertFalse(http.sent.toString("UTF-8").contains(KEY));
    }

    private void assertSingleAttempt() {
        assertEquals(1, opens.get());
        assertEquals(1, http.outputCalls);
        assertEquals(1, http.statusCalls);
        assertEquals(0, http.disconnected.getCount());
    }

    private static void fails(String code, Executable call) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, call);
        assertEquals(code, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static final class Stub extends HttpURLConnection {
        private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        private final CountDownLatch disconnected = new CountDownLatch(1);
        private String target;
        private InputStream input = new ByteArrayInputStream(OPEN_OK.getBytes(UTF_8));
        private IOException statusFailure;
        private int status = 200;
        private int inputCalls, outputCalls, errorCalls, statusCalls;
        private long length = -1;
        private String mediaType = "application/json; charset=utf-8";
        private String encoding;
        private boolean holdHeaders;
        private volatile boolean enteredHeaders, fixtureExpired;

        Stub() throws IOException { super(new URL(CLOUD)); }
        void body(String reply) { input = new ByteArrayInputStream(reply.getBytes(UTF_8)); }
        int fixedBytes() { return fixedContentLength; }
        @Override public void connect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { disconnected.countDown(); }
        @Override public OutputStream getOutputStream() { outputCalls++; return sent; }
        @Override public InputStream getInputStream() { inputCalls++; return input; }
        @Override public InputStream getErrorStream() { errorCalls++; return null; }
        @Override public long getContentLengthLong() { return length; }
        @Override public String getContentType() { return mediaType; }
        @Override public String getContentEncoding() { return encoding; }
        @Override public int getResponseCode() throws IOException {
            statusCalls++;
            enteredHeaders = true;
            if (statusFailure != null) { throw statusFailure; }
            if (holdHeaders) {
                // A blocked socket may ignore interrupts. Only a real disconnect releases this fixture.
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (disconnected.getCount() != 0) {
                    try {
                        fixtureExpired = !disconnected.await(until - System.nanoTime(), TimeUnit.NANOSECONDS);
                        break;
                    } catch (InterruptedException ignored) { /* wait for disconnect, not Future.cancel */ }
                }
            }
            return status;
        }
    }
}
