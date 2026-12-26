package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.dialect.DatabaseProduct;
import com.sqlmanager.common.dialect.DatabaseProductRegistry;
import com.sqlmanager.common.security.ProjectAccessException;
import com.sqlmanager.entity.ProjectMember;
import com.sqlmanager.service.ProjectAccessService;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlReconcileService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** The AI routes do not go through the ETL path-variable ACL. Authorize before obtaining any evidence. */
@Service
public class AiContextService {
    private static final List<String> ADMIN = Arrays.asList("JdbcDriverManagement", "UserManagement", "SecretList", "AuditLog", "Observability");
    private static final List<String> OPERATORS = Arrays.asList("DataSource", "ProjectWizard", "FlowCreate");
    private static final List<String> SHARED = Arrays.asList("Dashboard", "ProjectList", "ProjectDetail", "FlowList", "FlowDesigner",
            "RunMonitor", "ScheduleList", "ValidationStandalone", "ValidationReport", "TypeMapping", "SqlWorkbench",
            "SchemaGovernance", "AlertCenter", "SystemConfig", "AssetList");
    private static final List<String> DIAGNOSTICS = Arrays.asList("RunMonitor", "FlowDesigner", "AlertCenter", "Observability", "ScheduleList");
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String FLOW_SCOPE = "SELECT f.id,f.revision,fp.project_id,fp.revision AS binding_revision";
    private static final String BINDING = " LEFT JOIN t_etl_flow_project fp ON fp.flow_id=f.id";
    private static final String RUN_SCOPE = FLOW_SCOPE + ",r.execution_generation,r.snapshot_hash,r.status"
            + " FROM t_etl_run r JOIN t_etl_flow f ON r.flow_id=f.id" + BINDING + " WHERE r.id=?";

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;
    private final EtlFlowStore runs;
    private final EtlReconcileService reports;

    public AiContextService(JdbcTemplate jdbc, ProjectAccessService access, EtlFlowStore runs, EtlReconcileService reports) {
        this.jdbc = jdbc;
        this.access = access;
        this.runs = runs;
        this.reports = reports;
    }

    public ObjectNode resolve(long userId, String role, ObjectNode input) {
        try {
            if (userId <= 0 || !Arrays.asList("ADMIN", "DBA", "VIEWER").contains(role)) throw forbidden();
            Request request = new Request(input, role);
            Scope scope = authorize(request, userId, role);
            AiContextEvidence out = new AiContextEvidence(request.english);
            if (request.dialect != null) out.dialect(request.dialect);
            if (scope.flow != null && request.revision != null) out.draft(scope.revision);
            if (request.run != null) {
                Map<String, Object> facts = runs.getRunFacts(request.run);
                scope.checkRun(request, facts);
                Map<String, Object> detail = runs.getRunDetails(request.run);
                scope.checkRun(request, detail);
                out.run(facts, detail);
                if ("COMMIT_OUTCOME_UNKNOWN".equals(scope.status)) targetEvidence(request, scope, out);
                out.report(facts, reports.getReport(request.run));
                if ("AlertCenter".equals(request.page)) {
                    if ("ADMIN".equals(role)) deliveries(request, out);
                    else out.noDeliveryAccess();
                }
            } else {
                out.noRun(request.page, request.task);
            }
            // ETL reads own independent transactions. Never combine a report from one scope with
            // facts from another, or return a response after a concurrent membership revocation.
            if (scope.flow != null) scope.checkUnchanged(authorize(request, userId, role));
            return out.finish(scope.project, request.disclose);
        } catch (Rejection rejection) {
            throw rejection;
        } catch (ProjectAccessException denied) {
            throw forbidden();
        } catch (RuntimeException unavailable) {
            // Do not pass JDBC/mapper/worker text, identifiers or causes to the orchestrator.
            throw new IllegalArgumentException("AI_UNAVAILABLE");
        }
    }

    private Scope authorize(Request request, long userId, String role) {
        Scope scope;
        if (request.run == null && request.flow == null) {
            scope = new Scope();
            scope.project = request.project;
        } else {
            boolean run = request.run != null;
            // v8 ownership is authoritative. Query failures must not turn into GLOBAL access.
            List<Scope> rows = jdbc.query(run ? RUN_SCOPE : FLOW_SCOPE + " FROM t_etl_flow f" + BINDING + " WHERE f.id=?",
                    (row, index) -> {
                        Scope result = new Scope();
                        result.flow = row.getString("id");
                        result.revision = row.getLong("revision");
                        result.project = row.getObject("project_id", Long.class);
                        result.binding = row.getObject("binding_revision", Long.class);
                        if (run) {
                            result.generation = row.getLong("execution_generation");
                            result.hash = row.getString("snapshot_hash");
                            result.status = row.getString("status");
                        }
                        return result;
                    }, run ? request.run : request.flow);
            if (rows.size() != 1) throw forbidden();
            scope = rows.get(0);
            if ((scope.binding == null) != (scope.project == null)
                    || request.flow != null && !request.flow.equals(scope.flow)
                    || request.project != null && !request.project.equals(scope.project)) throw forbidden();
            if (scope.project == null) access.requireOperator(role);
        }
        if (scope.project != null) {
            ProjectMember membership = "WORKFLOW".equals(request.task)
                    ? access.requireWrite(scope.project, userId, role) : access.requireRead(scope.project, userId, role);
            if (membership != null) scope.membership = membership.getRevision();
        }
        // Only compare versions after authorization, so an unauthorised caller cannot probe them.
        if (request.revision != null && request.revision != scope.revision
                || request.generation != null && request.generation != scope.generation) throw conflict();
        return scope;
    }

    /** UNKNOWN retains its target lock. Only a single locked target supports baseline/recheck;
     * never invoke the adapter, fetch the observation payload, or make a reconciliation decision. */
    private void targetEvidence(Request request, Scope scope, AiContextEvidence out) {
        jdbc.query("SELECT e.phase,e.verdict_class FROM t_etl_run_evidence e JOIN t_etl_target_lock l"
                        + " ON l.run_id=e.run_id AND l.execution_generation=e.execution_generation AND l.target_key=e.target_key"
                        + " WHERE e.run_id=? AND e.execution_generation=? AND e.snapshot_hash=? AND e.adapter='COUNT_PK_DIGEST'"
                        + " AND (SELECT COUNT(*) FROM t_etl_target_lock WHERE run_id=? AND execution_generation=?)=1"
                        + " ORDER BY e.phase",
                rows -> {
                    String baseline = null, recheck = null;
                    while (rows.next()) {
                        if ("BASELINE".equals(rows.getString(1))) baseline = rows.getString(2);
                        if (com.sqlmanager.service.etl.EtlRunEvidenceStore.isRecheck(rows.getString(1))) {
                            recheck = rows.getString(2);
                        }
                    }
                    out.observations(baseline, recheck);
                    return null;
                }, request.run, scope.generation, scope.hash, request.run, scope.generation);
    }

    /** Match only terminal receipts for this generation, not legacy/test deliveries or another attempt's run. */
    private void deliveries(Request request, AiContextEvidence out) {
        // TerminalReceipt stores alt:<UUID>:<generation>:<single digit attempt> in the v11 primary key.
        String pattern = "alt:________-____-____-____-____________:" + request.generation + ":_";
        jdbc.query("SELECT COUNT(*),SUM(CASE WHEN status='FAILED' THEN 1 ELSE 0 END),"
                        + "SUM(CASE WHEN status='SENT' THEN 1 ELSE 0 END) FROM etl_alert_delivery_log WHERE run_id=? AND id LIKE ?",
                row -> { out.deliveries(row.getLong(1), row.getLong(2), row.getLong(3)); }, request.run, pattern);
    }

    private static final class Scope {
        String flow, hash, status;
        long revision, generation;
        Long project, binding, membership;

        void checkRun(Request request, Map<String, Object> data) {
            if (data == null || !request.run.equals(data.get("id")) || !flow.equals(data.get("flowId"))
                    || !Long.valueOf(generation).equals(data.get("executionGeneration")) || hash == null
                    || !hash.matches("[0-9a-f]{64}") || !hash.equals(data.get("snapshotHash"))
                    || status == null || !status.equals(data.get("status"))) throw conflict();
        }

        void checkUnchanged(Scope current) {
            if (!Objects.equals(project, current.project) || !Objects.equals(flow, current.flow)) throw forbidden();
            if (!Objects.equals(membership, current.membership) || !Objects.equals(binding, current.binding)
                    || revision != current.revision || generation != current.generation
                    || !Objects.equals(hash, current.hash) || !Objects.equals(status, current.status)) throw conflict();
        }
    }

    private static final class Request {
        final String page, task, flow, run, dialect;
        final Long revision, generation, project;
        final boolean english, disclose;

        Request(ObjectNode input, String role) {
            if (input == null) throw invalid();
            page = input.path("page").textValue();
            task = input.path("task").textValue();
            if (!SHARED.contains(page) && !OPERATORS.contains(page) && !ADMIN.contains(page)) throw invalid();
            if (ADMIN.contains(page) && !"ADMIN".equals(role) || OPERATORS.contains(page) && "VIEWER".equals(role)) throw forbidden();
            boolean schema = "SchemaGovernance".equals(page) || "TypeMapping".equals(page);
            boolean sql = "SqlWorkbench".equals(page);
            boolean workflow = "WORKFLOW".equals(task);
            if (!("HELP".equals(task) || "DIAGNOSE".equals(task) && DIAGNOSTICS.contains(page)
                    || "SQL".equals(task) && sql || "SCHEMA".equals(task) && schema
                    || workflow && ("FlowDesigner".equals(page) || "FlowCreate".equals(page)))) throw invalid();
            if (workflow && "VIEWER".equals(role)) throw forbidden();
            english = "en-US".equals(input.path("locale").textValue());
            if (!english && !"zh-CN".equals(input.path("locale").textValue())) throw invalid();
            if (!input.path("includeContext").isBoolean()) throw invalid();
            disclose = input.get("includeContext").booleanValue();
            flow = id(input, "flowId");
            run = id(input, "runId");
            project = number(input, "projectId");
            revision = number(input, "revision");
            generation = number(input, "generation");
            if ((run == null) != (generation == null) || revision != null && flow == null
                    || flow != null && revision == null && (run == null || workflow)
                    || flow != null && !DIAGNOSTICS.contains(page) && !"FlowList".equals(page)
                    || run != null && (!DIAGNOSTICS.contains(page) || workflow)) throw invalid();
            if (run != null && "VIEWER".equals(role)) throw forbidden(); // EtlRunController
            if (input.has("dialect")) {
                String code = input.get("dialect").textValue();
                if ((!sql && !schema) || code == null || !code.matches("[a-zA-Z0-9_]{1,32}")) throw invalid();
                DatabaseProduct product = DatabaseProductRegistry.find(code);
                if (product == null && !"ANSI".equalsIgnoreCase(code)) throw invalid();
                dialect = product == null ? "ANSI" : product.getCode();
            } else dialect = null;
        }

        private static Long number(ObjectNode input, String key) {
            JsonNode value = input.get(key);
            if (value == null) return null;
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) throw invalid();
            return value.longValue();
        }

        private static String id(ObjectNode input, String key) {
            if (!input.has(key)) return null;
            String value = input.get(key).textValue();
            if (value == null || !ID.matcher(value).matches()) throw invalid();
            return value.toLowerCase(Locale.ROOT);
        }
    }

    private static Rejection invalid() { return new Rejection("AI_INVALID_REQUEST"); }
    private static Rejection forbidden() { return new Rejection("AI_FORBIDDEN"); }
    private static Rejection conflict() { return new Rejection("AI_CONFLICT"); }

    private static final class Rejection extends IllegalArgumentException {
        Rejection(String code) { super(code); }
    }
}
