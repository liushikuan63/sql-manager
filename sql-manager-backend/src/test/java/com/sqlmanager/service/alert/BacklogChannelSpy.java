package com.sqlmanager.service.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.function.ToIntBiFunction;

/** BacklogPerformanceIT only. Leave rule selection, status handling and receipts in production code. */
public final class BacklogChannelSpy extends AlertCenterService {
    private final ToIntBiFunction<String, String> inbox;

    public BacklogChannelSpy(JdbcTemplate jdbc, ObjectMapper json, ToIntBiFunction<String, String> inbox) {
        super(jdbc, json);
        this.inbox = inbox;
    }

    @Override
    int sendSmtpEmail(String host, int port, String from, String to, String subject, String body,
                      String username, String credential, boolean useSsl, boolean useStartTls) {
        return inbox.applyAsInt(to, body); // no socket or SMTP server
    }
}
