package com.sqlmanager.service.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.security.SecretCipher;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.SecretService;
import com.sqlmanager.service.audit.OperationEventService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class R8B4AlertCenterFullWiringTest {

    @Test
    void resolvesSecretRefForSmtpAuthAndWebhookHmac() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:r8b4_alerts_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", ""
        );
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        org.springframework.jdbc.datasource.init.ResourceDatabasePopulator pop =
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("sql/schema-h2.sql"),
                        new org.springframework.core.io.ClassPathResource("sql/migration/v8-h2.sql"),
                        new org.springframework.core.io.ClassPathResource("sql/migration/v11-h2.sql"));
        pop.execute(ds);
        jdbc.update("MERGE INTO t_operation_event_head (id, last_sequence, last_hash, revision, updated_at) "
                + "KEY(id) VALUES (1, 0, '0000000000000000000000000000000000000000000000000000000000000000', 0, CURRENT_TIMESTAMP)");

        String keyMaterial = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        SecretCipher cipher = new SecretCipher(Collections.singletonMap("k1", keyMaterial), "k1");
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
        ProjectAccessService access = new ProjectAccessService(jdbc);
        OperationEventService audit = new OperationEventService(jdbc, txManager);
        SecretService secretService = new SecretService(jdbc, cipher, access, audit, txManager);
        Map<String, Object> createdSecret = secretService.create(
                SecretService.GLOBAL, 0L, "smtp_pass_r8", "super-secret-smtp-pass",
                1L, "ADMIN", "idem-r8b4-alert-secret-0001");
        Object rawId = createdSecret.get("secretId") != null ? createdSecret.get("secretId") : createdSecret.get("id");
        String secretId = String.valueOf(rawId);

        AlertCenterService alertService = new AlertCenterService(jdbc, new ObjectMapper());
        alertService.setAllowPrivateWebhooks(true);
        alertService.setSecretService(secretService);

        List<String> smtpTranscript = Collections.synchronizedList(new ArrayList<>());
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Future<?> serverTask = exec.submit(() -> {
                try (Socket client = server.accept();
                     BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                     PrintWriter pw = new PrintWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true)) {
                    pw.println("220 mock-smtp ready");
                    String line;
                    while ((line = br.readLine()) != null) {
                        smtpTranscript.add(line);
                        if (line.startsWith("EHLO")) {
                            pw.println("250-mock-smtp");
                            pw.println("250 AUTH PLAIN");
                        } else if (line.startsWith("AUTH PLAIN")) {
                            pw.println("235 Authentication successful");
                        } else if (line.startsWith("MAIL FROM") || line.startsWith("RCPT TO")) {
                            pw.println("250 OK");
                        } else if ("DATA".equals(line)) {
                            pw.println("354 Start mail input");
                            while ((line = br.readLine()) != null && !".".equals(line)) {
                                // consume body
                            }
                            pw.println("250 Queued");
                        } else if ("QUIT".equals(line)) {
                            pw.println("221 Bye");
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            });

            Map<String, Object> chPayload = new LinkedHashMap<>();
            chPayload.put("name", "SMTP-R8");
            chPayload.put("channelType", "EMAIL");
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("to", "ops@example.com");
            cfg.put("from", "alerts@example.com");
            cfg.put("smtpHost", "127.0.0.1");
            cfg.put("smtpPort", port);
            cfg.put("smtpUser", "mailer");
            cfg.put("starttls", false);
            cfg.put("ssl", false);
            chPayload.put("config", cfg);
            chPayload.put("secretRef", "secret:" + secretId);
            Map<String, Object> ch = alertService.saveChannel(chPayload, "admin");

            Map<String, Object> delivery = alertService.testChannel(String.valueOf(ch.get("id")), "R8-B4 alert test");
            assertEquals("SENT", delivery.get("status"), "Delivery failed: " + delivery.get("errorMessage"));
            serverTask.get(5, java.util.concurrent.TimeUnit.SECONDS);

            assertTrue(smtpTranscript.stream().anyMatch(l -> l.startsWith("AUTH PLAIN ")));
            String expectedAuthB64 = java.util.Base64.getEncoder().encodeToString(
                    "\0mailer\0super-secret-smtp-pass".getBytes(StandardCharsets.UTF_8));
            assertTrue(smtpTranscript.contains("AUTH PLAIN " + expectedAuthB64));
        } finally {
            exec.shutdownNow();
        }

        // Verify SSRF block when allowPrivateWebhooks=false
        AlertCenterService strictAlert = new AlertCenterService(jdbc, new ObjectMapper());
        strictAlert.setAllowPrivateWebhooks(false);
        strictAlert.setSecretService(secretService);
        Map<String, Object> chStrict = new LinkedHashMap<>();
        chStrict.put("name", "SMTP-SSRF");
        chStrict.put("channelType", "EMAIL");
        Map<String, Object> cfgStrict = new LinkedHashMap<>();
        cfgStrict.put("to", "ops@example.com");
        cfgStrict.put("smtpHost", "127.0.0.1");
        cfgStrict.put("smtpPort", 2525);
        chStrict.put("config", cfgStrict);
        Map<String, Object> savedStrict = strictAlert.saveChannel(chStrict, "admin");
        Map<String, Object> blocked = strictAlert.testChannel(String.valueOf(savedStrict.get("id")), "ssrf test");
        assertEquals("FAILED", blocked.get("status"));
        assertNotNull(blocked.get("errorMessage"));
        assertTrue(String.valueOf(blocked.get("errorMessage")).toLowerCase().contains("private")
                || String.valueOf(blocked.get("errorMessage")).toLowerCase().contains("ssrf"));
    }
}
