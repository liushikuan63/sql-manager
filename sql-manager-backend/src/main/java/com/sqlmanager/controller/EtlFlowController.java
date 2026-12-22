package com.sqlmanager.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sqlmanager.common.result.Result;
import com.sqlmanager.config.RequireRoles;
import com.sqlmanager.config.RuntimeExecutionGate;
import com.sqlmanager.service.etl.EtlFlowException;
import com.sqlmanager.service.etl.EtlFlowStore;
import com.sqlmanager.service.etl.EtlFlowStore.ReleaseSource;
import com.sqlmanager.service.etl.EtlGraphContract;
import com.sqlmanager.service.etl.EtlJdbcCompiler;
import com.sqlmanager.service.etl.EtlPromotionDiff;
import com.sqlmanager.service.etl.EtlSchemaDiff;
import com.sqlmanager.service.etl.EtlSchemaDiffStore;
import com.sqlmanager.service.etl.EtlLineageStore;
import com.sqlmanager.service.etl.EtlEnvironment;
import com.sqlmanager.service.etl.EtlEnvironmentBinding;
import com.sqlmanager.service.etl.EtlEnvironmentProvider;
import com.sqlmanager.entity.DataSource;
import com.sqlmanager.mapper.DataSourceMapper;
import com.sqlmanager.service.etl.EtlTargetTableService;
import com.sqlmanager.service.etl.EtlParameterContract;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/etl")
public class EtlFlowController {
    private final EtlFlowStore store;
    private final EtlJdbcCompiler compiler;
    private final RuntimeExecutionGate gate;
    private final EtlEnvironmentProvider environments;
    private final DataSourceMapper dataSources;
    private EtlTargetTableService targetTables;

    @org.springframework.beans.factory.annotation.Autowired
    public void setTargetTables(EtlTargetTableService targetTables) { this.targetTables = targetTables; }

    public EtlFlowController(EtlFlowStore store, EtlJdbcCompiler compiler, RuntimeExecutionGate gate,
                             EtlEnvironmentProvider environments, DataSourceMapper dataSources) {
        this.store = store;
        this.compiler = compiler;
        this.gate = gate;
        this.environments = environments;
        this.dataSources = dataSources;
    }

    @GetMapping("/environment")
    public Result<?> environment() {
        gate.assertReady();
        return Result.success(environments.current().describe());
    }

    @PostMapping(value = "/environment/resolve", consumes = "application/json")
    public Result<?> resolveEnvironment(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "ref");
        String ref = EtlEnvironmentBinding.requireRef(EtlGraphContract.text(body, "ref", 128, false));
        DataSource dataSource = EtlEnvironmentBinding.resolve(dataSources, ref);
        return Result.success(EtlEnvironmentBinding.resolvedView(ref, dataSource));
    }

    @GetMapping("/flows")
    public Result<?> list(@RequestParam(defaultValue = "1") int page,
                          @RequestParam(defaultValue = "20") int pageSize,
                          @RequestParam(defaultValue = "") String query) {
        gate.assertReady();
        pagination(page, pageSize);
        if (query.length() > 120) throw new EtlFlowException("ETL_INVALID_PARAMETER", 400);
        return Result.success(query.trim().isEmpty() ? store.listFlows(page, pageSize) : store.listFlows(page, pageSize, query));
    }

    @PostMapping(value = "/flows", consumes = "application/json")
    public ResponseEntity<Result<?>> create(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "name", "description", "definition");
        String name = EtlGraphContract.text(body, "name", 120, false);
        String description = body.has("description") ? EtlGraphContract.text(body, "description", 2000, true) : "";
        Map<String, Object> flow = store.create(actor(request), key(request), name, description, draft(body));
        return ResponseEntity.status(201).body(Result.success(flow));
    }

    @GetMapping("/flows/{flowId}")
    public Result<?> get(@PathVariable String flowId) {
        gate.assertReady();
        return Result.success(store.getFlow(flowId));
    }

    @PostMapping(value = "/flows/import", consumes = "application/json")
    public ResponseEntity<Result<?>> importFlow(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream(), EtlGraphContract.MAX_IMPORT_JSON_BYTES);
        EtlGraphContract.fields(body, "format", "formatVersion", "name", "description", "definition");
        if (!"SQL_MANAGER_ETL_FLOW".equals(EtlGraphContract.text(body, "format", 32, false))) {
            throw new EtlFlowException("ETL_INVALID_DRAFT", 422);
        }
        EtlGraphContract.integer(body, "formatVersion", 1, 1);
        return ResponseEntity.status(201).body(Result.success(store.create(actor(request), key(request),
                EtlGraphContract.text(body, "name", 120, false),
                body.has("description") ? EtlGraphContract.text(body, "description", 2000, true) : "", draft(body))));
    }

    @GetMapping("/flows/{flowId}/export")
    public Result<?> exportFlow(@PathVariable String flowId) {
        gate.assertReady();
        Map<String, Object> source = store.getFlow(flowId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("format", "SQL_MANAGER_ETL_FLOW");
        result.put("formatVersion", 1);
        result.put("name", source.get("name"));
        result.put("description", source.get("description"));
        result.put("definition", source.get("definition"));
        return Result.success(result);
    }

    @PostMapping(value = "/flows/{flowId}/clone", consumes = "application/json")
    public ResponseEntity<Result<?>> cloneFlow(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision", "name");
        return ResponseEntity.status(201).body(Result.success(store.cloneFlow(actor(request), flowId, revision(body),
                EtlGraphContract.text(body, "name", 120, false), key(request))));
    }

    @PostMapping(value = "/flows/{flowId}/versions/{versionId}/restore", consumes = "application/json")
    public Result<?> restore(@PathVariable String flowId, @PathVariable String versionId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision");
        return Result.success(store.restoreVersion(actor(request), flowId, versionId, revision(body), key(request)));
    }

    @PutMapping(value = "/flows/{flowId}/draft", consumes = "application/json")
    public Result<?> update(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision", "name", "description", "definition");
        return Result.success(store.updateDraft(actor(request), flowId, revision(body),
                EtlGraphContract.text(body, "name", 120, false),
                body.has("description") ? EtlGraphContract.text(body, "description", 2000, true) : "", draft(body)));
    }

    @PostMapping(value = "/flows/{flowId}/validate", consumes = "application/json")
    public Result<?> validate(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision", "environmentCode");
        EtlEnvironment environment = environments.current();
        requireEnvironment(body, environment);
        long revision = revision(body);
        JsonNode definition = (JsonNode) store.getDraftForValidation(flowId, revision).get("definition");
        ObjectNode snapshot = compiler.compile(definition, store::resolveSubflow);
        ObjectNode binding = EtlEnvironmentBinding.describe(definition, snapshot, environment);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("valid", true);
        response.put("draftRevision", revision);
        response.put("protocolVersion", snapshot.path("protocolVersion").asInt());
        response.put("capabilityVersion", snapshot.path("capabilityVersion").asText());
        response.put("plan", snapshot.path("plan"));
        response.put("environment", environment.describe());
        response.put("binding", binding);
        response.put("bindingHash", EtlEnvironmentBinding.hash(binding));
        return Result.success(response);
    }

    @RequireRoles({"ADMIN", "DBA"})
    @PostMapping(value = "/flows/{flowId}/target-table/preview", consumes = "application/json")
    public Result<?> previewTargetTable(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode input = body(request);
        EtlGraphContract.fields(input, "expectedRevision", "environmentCode", "nodeId");
        String environment = targetEnvironment(input);
        return Result.success(targetTables.preview(actor(request), flowId, revision(input), environment,
                EtlGraphContract.text(input, "nodeId", 128, false)));
    }

    @RequireRoles({"ADMIN", "DBA"})
    @PostMapping(value = "/flows/{flowId}/target-table/create", consumes = "application/json")
    public Result<?> createTargetTable(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode input = body(request);
        EtlGraphContract.fields(input, "expectedRevision", "environmentCode", "nodeId", "planHash", "confirm");
        String environment = targetEnvironment(input);
        String plan = EtlGraphContract.text(input, "planHash", 64, false);
        if (!input.path("confirm").isBoolean() || !input.get("confirm").booleanValue() || !plan.matches("[0-9a-f]{64}")) {
            throw new EtlFlowException("ETL_TABLE_CREATION_INVALID", 422);
        }
        return Result.success(targetTables.create(actor(request), flowId, revision(input), environment,
                EtlGraphContract.text(input, "nodeId", 128, false), plan, key(request)));
    }

    private String targetEnvironment(ObjectNode input) {
        String code = EtlGraphContract.text(input, "environmentCode", 64, false);
        requireEnvironment(input, environments.current());
        return code;
    }

    @PostMapping(value = "/flows/{flowId}/publish", consumes = "application/json")
    public Result<?> publish(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision", "environmentCode", "acknowledgeIncompatible");
        EtlEnvironment environment = environments.current();
        requireEnvironment(body, environment);
        long revision = revision(body);
        boolean acknowledge = false;
        if (body.has("acknowledgeIncompatible") && !body.get("acknowledgeIncompatible").isNull()) {
            if (!body.get("acknowledgeIncompatible").isBoolean()) {
                throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400);
            }
            acknowledge = body.get("acknowledgeIncompatible").booleanValue();
        }
        final boolean acknowledged = acknowledge;
        final java.util.function.Function<JsonNode, JsonNode> factory = definition -> {
            try {
                return compiler.compile(definition, store::resolveSubflow);
            } catch (EtlJdbcCompiler.CompilationException rejected) {
                throw new EtlFlowException(rejected.getCode(), rejected.getStatus());
            } catch (EtlGraphContract.ContractException rejected) {
                throw new EtlFlowException(rejected.getCode(),
                        "ETL_ENVIRONMENT_BINDING_AMBIGUOUS".equals(rejected.getCode()) ? 409 : 422);
            }
        };
        // An unacknowledged publish keeps the pre-EXP-14A store call, so a caller that never sends the
        // new field reaches exactly the same code path as before.
        return Result.success(acknowledged
                ? store.publish(actor(request), flowId, revision, key(request), environment, true, factory)
                : store.publish(actor(request), flowId, revision, key(request), environment, factory));
    }

    /**
     * EXP-14A read-only schema diff: the draft revision is compiled in memory and compared with the
     * baseline version. No version, snapshot or diff row is written and no worker is started.
     */
    @RequireRoles({"ADMIN", "DBA", "VIEWER"})
    @PostMapping(value = "/flows/{flowId}/schema-diff", consumes = "application/json")
    public Result<?> schemaDiff(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision", "baseVersionId", "limit");
        long revision = revision(body);
        String baseVersionId = body.has("baseVersionId") && !body.get("baseVersionId").isNull()
                ? EtlGraphContract.text(body, "baseVersionId", 36, false) : null;
        int limit = body.has("limit")
                ? (int) EtlGraphContract.integer(body, "limit", 1, EtlSchemaDiff.MAX_LIMIT)
                : EtlSchemaDiff.DEFAULT_LIMIT;
        return Result.success(EtlSchemaDiffStore.diff(store, flowId, revision, baseVersionId, limit, definition -> {
            try {
                return compiler.compile(definition, store::resolveSubflow);
            } catch (EtlJdbcCompiler.CompilationException rejected) {
                throw new EtlFlowException(rejected.getCode(), rejected.getStatus());
            } catch (EtlGraphContract.ContractException rejected) {
                throw new EtlFlowException(rejected.getCode(),
                        "ETL_ENVIRONMENT_BINDING_AMBIGUOUS".equals(rejected.getCode()) ? 409 : 422);
            }
        }));
    }

    @GetMapping("/flows/{flowId}/versions")
    public Result<?> versions(@PathVariable String flowId, @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int pageSize) {
        gate.assertReady();
        pagination(page, pageSize);
        return Result.success(store.listVersions(flowId, page, pageSize));
    }

    @GetMapping("/flows/{flowId}/versions/{versionId}")
    public Result<?> version(@PathVariable String flowId, @PathVariable String versionId) {
        gate.assertReady();
        return Result.success(store.getVersion(flowId, versionId));
    }

    /** Read-only promotion diff: source envelope vs one published target version; never persists. */
    @RequireRoles({"ADMIN", "DBA", "VIEWER"})
    @PostMapping(value = "/flows/promotion/diff", consumes = "application/json")
    public Result<?> promotionDiff(HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = EtlGraphContract.readObject(request.getInputStream(), EtlGraphContract.MAX_IMPORT_JSON_BYTES);
        JsonNode definition;
        String targetFlowId;
        String targetVersionId;
        int limit;
        try {
            EtlGraphContract.fields(body, "source", "targetFlowId", "targetVersionId", "limit");
            JsonNode source = body.get("source");
            if (source == null || !source.isObject()) { throw new EtlFlowException("ETL_PROMOTION_INVALID", 422); }
            EtlGraphContract.fields(source, "format", "formatVersion", "name", "description", "definition");
            if (!"SQL_MANAGER_ETL_FLOW".equals(EtlGraphContract.text(source, "format", 32, false))
                    || EtlGraphContract.integer(source, "formatVersion", 1, 1) != 1L) {
                throw new EtlFlowException("ETL_PROMOTION_INVALID", 422);
            }
            EtlGraphContract.text(source, "name", 120, false);
            if (source.has("description")) { EtlGraphContract.text(source, "description", 2000, true); }
            definition = draft((ObjectNode) source);
            targetFlowId = EtlGraphContract.text(body, "targetFlowId", 36, false);
            targetVersionId = body.has("targetVersionId") && !body.get("targetVersionId").isNull()
                    ? EtlGraphContract.text(body, "targetVersionId", 36, false) : null;
            limit = body.has("limit") ? (int) EtlGraphContract.integer(body, "limit", 1, EtlPromotionDiff.MAX_LIMIT)
                    : EtlPromotionDiff.DEFAULT_LIMIT;
        } catch (EtlGraphContract.ContractException | EtlFlowException invalid) {
            if (invalid instanceof EtlFlowException && "ETL_PROMOTION_INVALID".equals(((EtlFlowException) invalid).getCode())) {
                throw (EtlFlowException) invalid;
            }
            throw new EtlFlowException("ETL_PROMOTION_INVALID", 422);
        }
        Map<String, Object> targetVersion;
        store.getFlow(targetFlowId);
        if (targetVersionId == null) {
            targetVersion = store.latestVersion(targetFlowId);
            if (targetVersion == null) { throw new EtlFlowException("ETL_PROMOTION_TARGET_MISMATCH", 409); }
        } else {
            try {
                targetVersion = store.getVersion(targetFlowId, targetVersionId);
            } catch (EtlFlowException missing) {
                if ("ETL_NOT_FOUND".equals(missing.getCode())) {
                    throw new EtlFlowException("ETL_PROMOTION_TARGET_MISMATCH", 409);
                }
                throw missing;
            }
        }
        JsonNode snapshot = targetVersion.get("snapshot") instanceof JsonNode ? (JsonNode) targetVersion.get("snapshot") : null;
        if (snapshot == null || !snapshot.path("definition").isObject()) {
            throw new EtlFlowException("ETL_SNAPSHOT_CORRUPT", 503);
        }
        JsonNode targetDefinition = snapshot.path("definition");
        Map<String, Object> comparison = EtlPromotionDiff.compare(definition, targetDefinition, limit);
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("flowId", targetFlowId);
        target.put("versionId", targetVersion.get("id"));
        target.put("versionNo", targetVersion.get("versionNo"));
        target.put("snapshotHash", targetVersion.get("snapshotHash"));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("identical", comparison.get("identical"));
        response.put("changes", comparison.get("changes"));
        response.put("truncated", comparison.get("truncated"));
        response.put("sourceHash", store.definitionHash(definition));
        response.put("targetHash", store.definitionHash(targetDefinition));
        response.put("target", target);
        return Result.success(response);
    }

    /** Append an immutable RELEASE record for an already published version. */
    @PostMapping(value = "/flows/{flowId}/releases", consumes = "application/json")
    public ResponseEntity<Result<?>> createRelease(@PathVariable String flowId, HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        try { EtlGraphContract.fields(body, "expectedRevision", "versionId", "source"); }
        catch (EtlGraphContract.ContractException invalid) { throw new EtlFlowException("ETL_RELEASE_INVALID", 422); }
        long revision = revision(body);
        String versionId;
        try { versionId = EtlGraphContract.text(body, "versionId", 36, false); }
        catch (EtlGraphContract.ContractException invalid) { throw new EtlFlowException("ETL_RELEASE_INVALID", 422); }
        ReleaseSource source = ReleaseSource.parse(body.get("source"));
        return ResponseEntity.status(201).body(Result.success(
                store.release(actor(request), flowId, revision, versionId, source, key(request))));
    }

    /** Newest-first immutable release ledger with the current release pointer. */
    @GetMapping("/flows/{flowId}/releases")
    public Result<?> releases(@PathVariable String flowId, @RequestParam(defaultValue = "1") int page,
                              @RequestParam(defaultValue = "20") int pageSize) {
        gate.assertReady();
        pagination(page, pageSize);
        return Result.success(store.listReleases(flowId, page, pageSize));
    }

    /** Record-level rollback: append a ROLLBACK row; historical versions and runs stay untouched. */
    @PostMapping(value = "/flows/{flowId}/releases/{releaseId}/rollback", consumes = "application/json")
    public Result<?> rollbackRelease(@PathVariable String flowId, @PathVariable String releaseId,
                                     HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "expectedRevision");
        return Result.success(store.rollbackRelease(actor(request), flowId, releaseId, revision(body), key(request)));
    }

    /** Read-only re-resolution of a frozen definition; the stored version is never modified. */
    @PostMapping(value = "/flows/{flowId}/versions/{versionId}/validate", consumes = "application/json")
    public Result<?> validateVersion(@PathVariable String flowId, @PathVariable String versionId,
                                     HttpServletRequest request) throws IOException {
        gate.assertReady();
        ObjectNode body = body(request);
        EtlGraphContract.fields(body, "environmentCode");
        EtlEnvironment environment = environments.current();
        requireEnvironment(body, environment);
        Map<String, Object> stored = store.getVersion(flowId, versionId);
        JsonNode snapshot = (JsonNode) stored.get("snapshot");
        JsonNode definition = snapshot.path("definition");
        // EXP-11C: re-resolving a frozen v5 version must re-read every referenced row, so a moved
        // referenced version surfaces as ETL_SUBFLOW_STALE instead of a silently different plan.
        ObjectNode compiled = compiler.compile(definition, store::resolveSubflow);
        ObjectNode binding = EtlEnvironmentBinding.describe(definition, compiled, environment);
        ObjectNode storedBinding = stored.get("binding") instanceof ObjectNode ? (ObjectNode) stored.get("binding") : null;
        boolean matches = storedBinding != null
                && environment.getCode().equals(storedBinding.path("environment").path("code").asText())
                && EtlGraphContract.canonical(storedBinding.path("entries"))
                .equals(EtlGraphContract.canonical(binding.path("entries")));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("valid", true);
        response.put("versionId", stored.get("id"));
        response.put("versionNo", stored.get("versionNo"));
        response.put("draftRevision", stored.get("draftRevision"));
        response.put("protocolVersion", compiled.path("protocolVersion").asInt());
        response.put("capabilityVersion", compiled.path("capabilityVersion").asText());
        response.put("plan", compiled.path("plan"));
        response.put("environment", environment.describe());
        response.put("binding", binding);
        response.put("bindingHash", EtlEnvironmentBinding.hash(binding));
        response.put("storedBinding", storedBinding);
        response.put("storedBindingsHash", stored.get("bindingsHash"));
        response.put("matchesStoredBinding", matches);
        return Result.success(response);
    }

    @GetMapping("/flows/{flowId}/runs")
    public Result<?> runs(@PathVariable String flowId, @RequestParam(defaultValue = "1") int page,
                          @RequestParam(defaultValue = "20") int pageSize) {
        gate.assertReady();
        pagination(page, pageSize);
        return Result.success(store.listRuns(flowId, page, pageSize));
    }

    @GetMapping("/runs")
    public Result<?> allRuns(@RequestParam(defaultValue = "1") int page,
                             @RequestParam(defaultValue = "20") int pageSize,
                             @RequestParam(defaultValue = "") String status,
                             @RequestParam(defaultValue = "") String flowId,
                             @RequestParam(defaultValue = "") String query) {
        gate.assertReady();
        if (page < 1 || page > 1000000 || pageSize < 1 || pageSize > 100) {
            throw new EtlFlowException("ETL_INVALID_PAGE", 400);
        }
        if (query.length() > 120) { throw new EtlFlowException("ETL_INVALID_ARGUMENT", 400); }
        return Result.success(store.listRuns(page, pageSize, status, flowId, query));
    }

    @GetMapping("/runs/{runId}")
    public Result<?> run(@PathVariable String runId) {
        gate.assertReady();
        return Result.success(store.getRunDetails(runId));
    }

    /**
     * EXP-14B read-only field lineage of one published version. VIEWER may read it: the answer is
     * derived from the frozen plan, so it exposes no run data, no credentials and no target rows.
     */
    @RequireRoles({"ADMIN", "DBA", "VIEWER"})
    @GetMapping("/flows/{flowId}/lineage")
    public Result<?> flowLineage(@PathVariable String flowId,
                                 @RequestParam(required = false) String versionId,
                                 @RequestParam(defaultValue = "") String field,
                                 @RequestParam(defaultValue = "down") String direction,
                                 @RequestParam(defaultValue = "1") int page,
                                 @RequestParam(defaultValue = "50") int pageSize) {
        gate.assertReady();
        return Result.success(store.flowLineage(flowId, versionId,
                EtlLineageStore.Query.parse(field, direction, page, pageSize)));
    }

    /**
     * EXP-14B read-only lineage bound to one run's frozen version identity. The lineage is plan
     * metadata, never commit evidence, so a read failure cannot affect the run and no response
     * reports the run as committed.
     */
    @RequireRoles({"ADMIN", "DBA", "VIEWER"})
    @GetMapping("/runs/{runId}/lineage")
    public Result<?> runLineage(@PathVariable String runId,
                                @RequestParam(defaultValue = "") String field,
                                @RequestParam(defaultValue = "down") String direction,
                                @RequestParam(defaultValue = "1") int page,
                                @RequestParam(defaultValue = "50") int pageSize) {
        gate.assertReady();
        return Result.success(store.runLineage(runId,
                EtlLineageStore.Query.parse(field, direction, page, pageSize)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<?>> rejected(Exception error) {
        int status;
        String code;
        if (error instanceof EtlFlowException) {
            status = ((EtlFlowException) error).getStatus();
            code = ((EtlFlowException) error).getCode();
        } else if (error instanceof EtlGraphContract.ContractException) {
            code = ((EtlGraphContract.ContractException) error).getCode();
            status = "ETL_REQUEST_TOO_LARGE".equals(code) ? 413
                    : ("ETL_INVALID_JSON".equals(code) || "ETL_INVALID_UTF8".equals(code) ? 400
                    : "ETL_ENVIRONMENT_BINDING_AMBIGUOUS".equals(code) ? 409 : 422);
        } else if (error instanceof EtlJdbcCompiler.CompilationException) {
            status = ((EtlJdbcCompiler.CompilationException) error).getStatus();
            code = ((EtlJdbcCompiler.CompilationException) error).getCode();
        } else if (error instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) {
            status = 400;
            code = "ETL_INVALID_PARAMETER";
        } else {
            status = gate.isReady() ? 500 : 503;
            code = status == 503 ? "ETL_RUNTIME_UNAVAILABLE" : "ETL_INTERNAL_ERROR";
        }
        return ResponseEntity.status(status).body(Result.localizedFail(status, code, "etl.error." + code));
    }

    private static ObjectNode body(HttpServletRequest request) throws IOException {
        return EtlGraphContract.readObject(request.getInputStream());
    }

    private static JsonNode draft(ObjectNode body) {
        JsonNode definition = body.get("definition");
        EtlGraphContract.fields(definition, EtlParameterContract.definitionFields());
        EtlParameterContract.validateSchema(definition);
        EtlGraphContract.integer(definition, "protocolVersion", 1, 2);
        if (!definition.path("nodes").isArray() || definition.path("nodes").size() > 128
                || !definition.path("edges").isArray() || definition.path("edges").size() > 512) {
            throw new EtlFlowException("ETL_INVALID_DRAFT", 422);
        }
        return definition;
    }

    private static long revision(ObjectNode body) {
        return EtlGraphContract.integer(body, "expectedRevision", 0, Long.MAX_VALUE);
    }

    /** The caller must opt in to the serving deployment; a mismatch never falls back silently. */
    private static void requireEnvironment(ObjectNode body, EtlEnvironment environment) {
        if (!body.has("environmentCode")) { return; }
        String requested = EtlGraphContract.text(body, "environmentCode", 64, false);
        if (!requested.equals(environment.getCode())) {
            throw new EtlFlowException("ETL_ENVIRONMENT_CODE_MISMATCH", 409);
        }
    }

    private static long actor(HttpServletRequest request) {
        Object actor = request.getAttribute("userId");
        if (!(actor instanceof Long) || (Long) actor < 1) throw new EtlFlowException("ETL_AUTH_REQUIRED", 401);
        return (Long) actor;
    }

    private static String key(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders("Idempotency-Key");
        String key = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements() || key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new EtlFlowException("ETL_IDEMPOTENCY_KEY_REQUIRED", 400);
        }
        return key;
    }

    private static void pagination(int page, int pageSize) {
        if (page < 1 || page > 100000 || pageSize < 1 || pageSize > 100) {
            throw new EtlFlowException("ETL_INVALID_PAGINATION", 400);
        }
    }
}
