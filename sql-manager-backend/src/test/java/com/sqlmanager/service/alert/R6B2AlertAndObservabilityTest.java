package com.sqlmanager.service.alert;

import com.sqlmanager.service.observability.ObservabilityService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R6B2AlertAndObservabilityTest {

    @Test
    void hmacSignaturesAreDeterministicAndNonEmpty() throws Exception {
        String ding = AlertCenterService.computeDingTalkSign(1700000000000L, "sec-ding");
        String feishu = AlertCenterService.computeFeishuSign(1700000000L, "sec-feishu");
        String generic = AlertCenterService.computeWebhookHmacHex(1700000000000L, "{\"msg\":\"hi\"}", "sec-hook");

        assertNotNull(ding);
        assertFalse(ding.isEmpty());
        assertEquals(ding, AlertCenterService.computeDingTalkSign(1700000000000L, "sec-ding"));
        assertNotNull(feishu);
        assertFalse(feishu.isEmpty());
        assertEquals(64, generic.length());
    }

    @Test
    void smtpEmailDeliversToMockSmtpServerAndFailsWhenHostMissing() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r6b2_alert_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE etl_alert_channel (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128), channel_type VARCHAR(32), config_json TEXT, secret_ref VARCHAR(128), enabled BOOLEAN, created_by VARCHAR(64), created_at TIMESTAMP, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE etl_alert_rule (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128), flow_id VARCHAR(64), event_type VARCHAR(64), channel_id VARCHAR(64), cooldown_seconds INT, enabled BOOLEAN, created_at TIMESTAMP, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE etl_alert_delivery_log (id VARCHAR(64) PRIMARY KEY, rule_id VARCHAR(64), channel_id VARCHAR(64), run_id VARCHAR(64), event_type VARCHAR(64), status VARCHAR(32), http_status INT, error_message TEXT, delivered_at TIMESTAMP)");

        AlertCenterService alertService = new AlertCenterService(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        alertService.setAllowPrivateWebhooks(true);

        // Negative: EMAIL without smtpHost fails
        Map<String, Object> badCfg = new LinkedHashMap<String, Object>();
        badCfg.put("to", "ops@example.com");
        Map<String, Object> badPayload = new LinkedHashMap<String, Object>();
        badPayload.put("name", "Bad Email");
        badPayload.put("channelType", "EMAIL");
        badPayload.put("config", badCfg);
        badPayload.put("enabled", true);
        Map<String, Object> badCh = alertService.saveChannel(badPayload, "admin");
        Map<String, Object> badRes = alertService.testChannel(String.valueOf(badCh.get("id")), "test alert");
        assertEquals("FAILED", badRes.get("status"));

        // Positive: real SMTP handshake against embedded mock server
        AtomicReference<String> receivedData = new AtomicReference<String>("");
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = server.accept();
                     BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                     BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
                    w.write("220 mock.smtp Ready\r\n");
                    w.flush();
                    StringBuilder data = new StringBuilder();
                    boolean inData = false;
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (inData) {
                            if (".".equals(line)) {
                                inData = false;
                                w.write("250 OK queued\r\n");
                                w.flush();
                            } else {
                                data.append(line).append("\n");
                            }
                        } else if (line.startsWith("DATA")) {
                            inData = true;
                            w.write("354 End data with <CR><LF>.<CR><LF>\r\n");
                            w.flush();
                        } else if (line.startsWith("QUIT")) {
                            w.write("221 Bye\r\n");
                            w.flush();
                            break;
                        } else {
                            w.write("250 OK\r\n");
                            w.flush();
                        }
                    }
                    receivedData.set(data.toString());
                } catch (Exception ignored) {
                    // test mock
                }
            });
            t.start();

            Map<String, Object> okCfg = new LinkedHashMap<String, Object>();
            okCfg.put("to", "ops@example.com");
            okCfg.put("from", "alert@dataforge.local");
            okCfg.put("smtpHost", "127.0.0.1");
            okCfg.put("smtpPort", port);
            Map<String, Object> okPayload = new LinkedHashMap<String, Object>();
            okPayload.put("name", "Real SMTP");
            okPayload.put("channelType", "EMAIL");
            okPayload.put("config", okCfg);
            okPayload.put("enabled", true);
            Map<String, Object> okCh = alertService.saveChannel(okPayload, "admin");
            Map<String, Object> okRes = alertService.testChannel(String.valueOf(okCh.get("id")), "real smtp test");
            t.join(5000);

            assertEquals("SENT", okRes.get("status"));
            assertEquals(250, okRes.get("httpStatus"));
            assertTrue(receivedData.get().contains("Subject: [DataForge] TEST"));
        }
    }

    @Test
    void observabilityTimeseriesReturnsBucketsAndRejectsInvalidRange() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r6b2_obs_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        ObservabilityService obs = new ObservabilityService(new JdbcTemplate(ds));
        Map<String, Object> res = obs.getTimeseriesTrends("24h", "1h");
        assertEquals("24h", res.get("range"));
        assertEquals(24, ((List<?>) res.get("buckets")).size());

        assertThrows(IllegalArgumentException.class, () -> obs.getTimeseriesTrends("999d", "1h"));
    }
}
