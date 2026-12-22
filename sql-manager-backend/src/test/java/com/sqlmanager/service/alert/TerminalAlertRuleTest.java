package com.sqlmanager.service.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.controller.AlertCenterController;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class TerminalAlertRuleTest {
    private AlertCenterService alerts;

    @BeforeEach
    void setup() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:terminal-rules-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("sql/migration/v11-h2.sql")).execute(ds);
        alerts = new AlertCenterService(new JdbcTemplate(ds), new ObjectMapper());
    }

    private Map<String, Object> rule(String event, Object threshold) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("name", "ops");
        rule.put("channelIds", Arrays.asList("mail", "mail"));
        rule.put("eventType", event);
        rule.put("threshold", threshold);
        return rule;
    }

    @Test
    void rejectUnsupportedOrMalformedThresholdsBeforePersisting() {
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(rule("RUN_FAILED", Collections.singletonMap("rejectedRows", 1))));
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(rule("SLA_BREACH", Collections.singletonMap("durationMs", -1))));
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(rule("SLA_BREACH", Collections.singletonMap("durationMs", 2.5))));
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(rule("REJECT_THRESHOLD", Collections.singletonMap("percent", 5))));
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(rule("REJECT_THRESHOLD", "5")));
        Map<String, Object> unscoped = rule("RUN_TIMEOUT", null);
        unscoped.put("scopeType", "SCHEDULE");
        assertThrows(IllegalArgumentException.class, () -> alerts.saveRule(unscoped));
        assertTrue(alerts.listRules().isEmpty());
    }

    @Test
    void slaApiRequiresAnExplicitDurationOnCreateAndUpdateButAcceptsZero() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AlertCenterController(alerts, null)).build();
        ObjectMapper json = new ObjectMapper();
        Map<String, Object> payload = rule("SLA_BREACH", null);
        for (boolean omitted : Arrays.asList(false, true)) {
            if (omitted) payload.remove("threshold");
            mvc.perform(post("/alerts/rules").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                    .andExpect(jsonPath("$.code").value(400))
                    .andExpect(jsonPath("$.message").value("SLA_BREACH requires threshold.durationMs (milliseconds)"));
            assertTrue(alerts.listRules().isEmpty());
        }
        payload.put("threshold", Collections.singletonMap("durationMs", 0));
        mvc.perform(post("/alerts/rules").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.threshold.durationMs").value(0))
                .andExpect(jsonPath("$.data.thresholdValid").value(true));
        payload.put("id", alerts.listRules().get(0).get("id"));
        payload.remove("threshold");
        mvc.perform(post("/alerts/rules").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(jsonPath("$.code").value(400));
        assertEquals(1, alerts.listRules().size());
        assertEquals(Collections.singletonMap("durationMs", 0), alerts.listRules().get(0).get("threshold"));
    }

    @Test
    void thresholdPersistsAndMissingFactsDoNotDispatch() {
        Map<String, Integer> limit = Collections.singletonMap("rejectedRows", 3);
        Map<String, Object> saved = alerts.saveRule(rule("REJECT_THRESHOLD", limit));
        assertEquals(limit, saved.get("threshold"));
        assertEquals(limit, alerts.listRules().get(0).get("threshold"));
        assertEquals(Collections.singletonList("mail"), alerts.listRules().get(0).get("channelIds"));
        assertTrue(alerts.evaluateAndDispatch("REJECT_THRESHOLD", "FLOW", "f", "run", "no metric").isEmpty());
        assertTrue(alerts.listDeliveries(5).isEmpty());
    }
}
