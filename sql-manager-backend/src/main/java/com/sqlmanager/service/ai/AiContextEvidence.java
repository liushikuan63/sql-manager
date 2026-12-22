package com.sqlmanager.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Per-request, positive projection. Never serialize an ETL map, a report detail or a model-supplied field. */
final class AiContextEvidence {
    private static final String UNKNOWN = "UNKNOWN";
    private static final List<String> STATES = Arrays.asList("QUEUED", "STARTING", "RUNNING", "COMMITTING", "CANCEL_REQUESTED",
            "SUCCEEDED", "FAILED", "CANCELLED", "COMMIT_OUTCOME_UNKNOWN", "PARTIALLY_COMMITTED");
    private static final List<String> TARGETS = Arrays.asList("COMMITTED", "PARTIALLY_COMMITTED", "ROLLED_BACK", "NOT_STARTED");
    private static final List<String> CODES = Arrays.asList("NONE", "INVALID_CONNECTION", "UNSUPPORTED_DATABASE", "UNSUPPORTED_COLUMN",
            "SCHEMA_DRIFT", "SOURCE_REQUIRES_PRIMARY_KEY", "SAME_PHYSICAL_TABLE", "NON_TRANSACTIONAL_TABLE", "UNSAFE_SQL_MODE",
            "TRANSACTION_SETUP_FAILED", "READ_FAILED", "WRITE_FAILED", "INVALID_VALUE", "ROW_LIMIT_EXCEEDED", "VALUE_LIMIT_EXCEEDED",
            "BATCH_LIMIT_EXCEEDED", "TIMEOUT", "STATE_LIMIT_EXCEEDED", "LOOKUP_DUPLICATE_KEY", "LOOKUP_LIMIT_EXCEEDED",
            "JOIN_LIMIT_EXCEEDED", "JOIN_CARDINALITY_EXCEEDED", "CANCELLED", "LEASE_LOST", "ADMISSION_DENIED", "HOOK_FAILED",
            "COMMIT_REJECTED", "COMMIT_ACK_FAILED", "COMMIT_FAILED", "ROLLBACK_FAILED", "ROLLBACK_ACK_FAILED", "INTERNAL_ERROR",
            "UPSERT_DUPLICATE_KEY", "WORKER_EXITED");

    private final boolean english;
    private final ObjectNode response = JsonNodeFactory.instance.objectNode();
    private final ArrayNode facts = response.putArray("facts");
    private final ArrayNode warnings = response.putArray("warnings");
    // Separate from local facts by construction: only canonical enums, booleans and measured totals.
    private final ObjectNode summary = JsonNodeFactory.instance.objectNode();
    private boolean restricted;

    AiContextEvidence(boolean english) { this.english = english; }

    ObjectNode finish(Long project, boolean disclose) {
        if (project != null) response.put("projectId", project);
        response.put("context", disclose && !restricted && summary.size() > 0 ? summary.toString() : "");
        return response.put("restricted", restricted);
    }

    private void fact(String source, String zh, String en, String value) {
        facts.addObject().put("label", english ? en : zh).put("value", value).put("source", source);
    }

    private void warn(String zh, String en) { warnings.add(english ? en : zh); }

    void dialect(String code) {
        fact("editor.dialect", "编辑器方言", "Editor dialect", code);
        summary.put("dialect", code);
    }

    void draft(long revision) {
        fact("flow.revision", "已保存草稿修订", "Saved draft revision", Long.toString(revision));
        warn("草稿修订不等于已发布版本；未读取画布内容。", "A saved draft is not a published version. Canvas contents were not read.");
    }

    void noRun(String page, String task) {
        if ("DIAGNOSE".equals(task) || "RunMonitor".equals(page)) {
            warn("未绑定运行代次。只能说明排查步骤，不能据此判断提交结果或重跑。",
                    "No run generation selected. Only general checks are possible; do not infer a commit or rerun.");
        } else if ("ValidationReport".equals(page) || "ValidationStandalone".equals(page)) {
            warn("未读取业务表或报告。抽样不能代表全量，指纹不一致不是差异行数。",
                    "No tables or reports were read. A sample is not a full scan. A checksum mismatch is not a row count.");
        } else if ("AlertCenter".equals(page)) {
            warn("未读取渠道或投递记录。触发规则不等于送达。", "No channels or deliveries were read. A trigger does not prove delivery.");
        } else if ("SQL".equals(task) || "WORKFLOW".equals(task)) {
            warn("仅提供草稿，未读取连接、原稿或业务数据。请在编辑器核对绑定，不会自动执行。",
                    "Draft only. No connection, editor text or business data was read. Verify bindings in the editor; nothing is executed.");
        } else {
            warn("仅提供页面指引，不代表已读取或验证业务数据。", "Page guidance only. Business data has not been read or verified.");
        }
    }

    void run(Map<String, Object> run, Map<String, Object> details) {
        String state = allowed(run.get("status"), STATES);
        String code = allowed(run.get("errorCode"), CODES);
        Object result = details.get("resultSummary");
        String target = result instanceof JsonNode ? allowed(((JsonNode) result).path("targetState").textValue(), TARGETS) : UNKNOWN;
        fact("run.executionGeneration", "执行代次", "Execution generation", count(run.get("executionGeneration")));
        fact("run.versionNo", "执行版本", "Run version", count(run.get("versionNo")));
        fact("run.status", "运行状态", "Run status", state);
        fact("result.targetState", "结果中的目标状态", "Target observation", target);
        fact("run.errorCode", "结果或监管器错误码", "Result or supervisor code", code);
        summary.put("status", state).put("targetState", target).put("errorCode", code);
        boolean committed = "SUCCEEDED".equals(state) && "COMMITTED".equals(target);
        boolean noCommit = ("FAILED".equals(state) || "CANCELLED".equals(state))
                && ("NOT_STARTED".equals(target) || "ROLLED_BACK".equals(target));
        restricted = !(committed || noCommit);
        if (details.containsKey("sinkReceipts")) targets(details.get("sinkReceipts"), committed);
        if (restricted) {
            warn("提交可能未决、部分成功或缺少一致凭证。不要整批重跑、释放锁或重置水位；先按提交顺序逐个核对目标回执。",
                    "Commit evidence is pending, partial or inconsistent. Do not rerun, release locks or reset watermarks. Verify each target in commit order.");
        }
        if (run.get("scheduleId") != null) fact("run.scheduled", "已关联调度", "Linked to a schedule", "true");
        if (run.get("rerunOfRunId") != null) {
            fact("run.rerunOfRunId", "重跑记录", "Rerun", "true");
            warn("这是重跑，未合并原运行的结果。请分开核对各次提交和幂等条件。",
                    "This is a rerun. Earlier results were not merged. Check each attempt and its idempotency separately.");
        }
        String read = metric("readRows", "读取行数", "Rows read", run.get("readRows"));
        String written = metric("writtenRows", "已提交写入行数", "Committed rows", committed && !restricted ? run.get("writtenRows") : null);
        String rejected = metric("rejectedRows", "拒绝行数", "Rejected rows", run.get("rejectedRows"));
        metric("durationMs", "耗时（毫秒）", "Duration (ms)", run.get("durationMs"));
        if (UNKNOWN.equals(read) || UNKNOWN.equals(written) || UNKNOWN.equals(rejected)) {
            warn("缺失计数为未知，不是零。批处理行数不等于已提交行数。",
                    "Missing counters are unknown, not zero. Batched rows are not committed rows.");
        }
        if (!UNKNOWN.equals(rejected) && !"0".equals(rejected)) {
            warn("存在拒绝行。请在原页面核对质量规则和拒绝计数，不要上传拒绝行。",
                    "Check quality rules and reject counts on the original page. Do not upload rejected rows.");
        }
        if ("CANCELLED".equals(state)) {
            warn("已取消不等于所有目标均已回滚，请核对目标证据。", "Cancellation alone does not prove rollback. Check target evidence.");
        }
        suggest(code);
    }

    private void targets(Object value, boolean committed) {
        if (!(value instanceof ArrayNode) || ((ArrayNode) value).size() < 1 || ((ArrayNode) value).size() > 8) {
            restricted = true;
            return;
        }
        int order = 0;
        for (JsonNode receipt : (ArrayNode) value) {
            order++;
            JsonNode position = receipt.path("commitOrder");
            String state = position.isIntegralNumber() && position.canConvertToInt() && position.intValue() == order
                    ? allowed(receipt.path("targetState").textValue(), TARGETS) : UNKNOWN;
            String key = "sink." + order + ".targetState";
            fact(key, "目标 " + order + " 回执", "Target " + order + " receipt", state);
            if (UNKNOWN.equals(state) || "PARTIALLY_COMMITTED".equals(state) || committed != "COMMITTED".equals(state)) restricted = true;
        }
    }

    void observations(String baseline, String recheck) {
        List<String> verdicts = Arrays.asList("OBSERVED", "INSUFFICIENT", "UNAVAILABLE");
        fact("evidence.baseline", "目标基线记录", "Target baseline record", allowed(baseline, verdicts));
        fact("evidence.recheck", "目标复查记录", "Target recheck record", allowed(recheck, verdicts));
        warn("仅读取同代单目标的观测状态，未验证时效或内容。OBSERVED 不能证明提交或回滚，须在原页面核对。",
                "Only observation status for one matching target was read. Verify freshness and contents on the run page. OBSERVED does not prove a commit or rollback.");
    }

    void report(Map<String, Object> run, Map<String, Object> report) {
        if (report == null || !run.get("id").equals(report.get("runId"))
                || !run.get("executionGeneration").equals(report.get("executionGeneration"))
                || !run.get("snapshotHash").equals(report.get("snapshotHash")) || !(report.get("detail") instanceof Map)) {
            warn("没有匹配当前代次和快照的对账报告，不能断言一致。", "No reconciliation matches this generation and snapshot. Equality is unproven.");
            return;
        }
        Map<?, ?> detail = (Map<?, ?>) report.get("detail");
        String coverage = allowed(detail.get("coverageMode"), Arrays.asList("FULL", "BOUNDED_SAMPLE", "COUNTERS_ONLY", "INCONSISTENT_SNAPSHOT"));
        String status = allowed(report.get("status"), Arrays.asList("MATCHED", "MISMATCH", "INCOMPLETE", "COUNTER_ONLY", "ERROR"));
        boolean full = "FULL".equals(coverage) && Boolean.TRUE.equals(detail.get("scanComplete"));
        if ("FULL".equals(coverage) && !full) coverage = UNKNOWN;
        if ("MATCHED".equals(status) && (!full || !Boolean.TRUE.equals(report.get("matched")))) status = "INCOMPLETE";
        fact("report.coverageMode", "对账范围", "Reconciliation coverage", coverage);
        fact("report.status", "对账结论", "Reconciliation status", status);
        summary.put("coverage", coverage).put("reconciliation", status);
        boolean sample = "BOUNDED_SAMPLE".equals(coverage);
        boolean noRows = sample && ("STABLE_SHARED_KEY_REQUIRED".equals(detail.get("inconclusiveReason"))
                || "0".equals(count(detail.get("sampledRowsSource"))) && "0".equals(count(detail.get("sampledRowsTarget"))));
        if (sample || "INCONSISTENT_SNAPSHOT".equals(coverage) || UNKNOWN.equals(coverage)
                || "INCOMPLETE".equals(status) || "ERROR".equals(status) || UNKNOWN.equals(status)) {
            // Never replace an unresolved-commit instruction with weaker advice about row counts.
            if (!restricted) {
                String local = noRows ? (english ? "No rows were sampled. Check the comparison keys and scope." : "未抽取任何行，请核对比较键和对账范围。")
                        : (english ? "The comparison is incomplete. Check the scope and snapshot." : "对账不完整，请核对比较范围和快照。");
                response.put("localAdvice", local + (english ? " This does not establish full equality. No model was called."
                        : "不能据此判定全量一致，未调用模型。"));
            }
            restricted = true;
        }
        Object kind = report.get("diffCountKind");
        if ("ERROR".equals(status) || UNKNOWN.equals(status)) {
            warn("对账结果不可用，不能推算差异行数。", "Reconciliation is unavailable. Do not estimate a difference count.");
        } else if (noRows) {
            warn("未扫描样本，不能推断全量结果。", "No rows were sampled. Full equality is unproven.");
        } else if (sample) {
            if ("SAMPLED_ROWS".equals(kind)) reportCount(report, "sampleDiffCount", "样本差异行数", "Sample differences");
            warn("仅有抽样证据，不得推断全量一致或估算全量差异行数。", "A sample cannot establish equality or a difference count for the entire dataset.");
        } else if (full && "EXACT_ROWS".equals(kind)) {
            reportCount(report, "exactDiffCount", "实算差异行数", "Compared row differences");
        } else if (full && "CHECKSUM_INDICATOR".equals(kind) && report.get("checksumMatched") instanceof Boolean) {
            fact("report.checksumMatched", "指纹一致", "Checksum match", report.get("checksumMatched").toString());
            warn("指纹比较是信号，不是逐行差异数量。", "A checksum comparison is a signal, not a count of differing rows.");
        } else if ("ROW_COUNT_DELTA".equals(kind)) {
            reportCount(report, "rowCountDelta", "表行数之差", "Table count delta");
            warn("行数之差不代表逐行内容差异。", "A count delta does not measure changed row contents.");
        } else if ("COUNTERS_ONLY".equals(coverage)) {
            if ("COUNTER_GAP".equals(kind) && Boolean.TRUE.equals(detail.get("counterApplicable"))) {
                reportCount(report, "counterGap", "计数守恒差", "Counter gap");
            }
            warn("仅有计数或结构检查，不代表逐行一致。过滤、合流或分流可能改变行数。",
                    "Counters or structure checks do not prove row equality. Filters, joins or routes can change row counts.");
        } else if (!full) {
            warn("对账覆盖不足，请核对快照和比较范围。", "Insufficient coverage. Check the snapshot and comparison scope.");
        }
    }

    void noDeliveryAccess() {
        warn("未读取管理员投递记录，告警触发不等于渠道送达。", "Administrator delivery records were not read. A trigger does not prove delivery.");
    }

    void deliveries(long attempts, long failed, long sent) {
        if (attempts == 0) {
            warn("没有本代次的投递回执，无法判断是否送达。", "No receipt for this generation. Delivery is unconfirmed.");
            return;
        }
        fact("delivery.failedAttempts", "失败的投递尝试", "Failed delivery attempts", Long.toString(failed));
        fact("delivery.sentAttempts", "已发送的投递尝试", "Sent attempts", Long.toString(sent));
        warn("投递尝试可能包含重试。发送不等于收件人已收到，渠道失败也不等于作业失败。",
                "A delivery count may include retries. Sent does not prove receipt, and channel failure does not mean the job failed.");
    }

    private String metric(String key, String zh, String en, Object raw) {
        String value = count(raw);
        fact("run." + key, zh, en, value);
        if (!UNKNOWN.equals(value)) summary.put(key, Long.parseLong(value));
        return value;
    }

    private void reportCount(Map<String, Object> report, String key, String zh, String en) {
        fact("report." + key, zh, en, count(report.get(key)));
    }

    private static String count(Object value) {
        return (value instanceof Long || value instanceof Integer) && ((Number) value).longValue() >= 0 ? value.toString() : UNKNOWN;
    }

    private static String allowed(Object value, List<String> choices) {
        return value instanceof String && choices.contains(value) ? (String) value : UNKNOWN;
    }

    private void suggest(String code) {
        switch (code) {
            case "TIMEOUT": warn("核对执行时限与最后成功步骤，不要仅凭耗时推断原因。", "Check the timeout budget and last completed step. Duration alone does not prove a cause."); break;
            case "WORKER_EXITED": warn("核对执行进程的退出记录与资源限制，不能据此断言回滚。", "Check worker exit records and resource limits. Exit does not prove rollback."); break;
            case "SCHEMA_DRIFT": case "UNSUPPORTED_COLUMN": warn("比较冻结版本和当前结构，核对类型与可空性。", "Compare frozen and current schema types and nullability."); break;
            case "READ_FAILED": warn("核对源端读取权限和连接可用性。", "Check source read access and availability."); break;
            case "WRITE_FAILED": warn("核对目标写权限、约束和事务回执。", "Check target write access, constraints and transaction receipts."); break;
            case "INVALID_CONNECTION": warn("在原页面核对连接配置与驱动兼容性，勿粘贴凭据。", "Check connection settings and driver compatibility locally. Never paste credentials."); break;
            case "INVALID_VALUE": warn("核对类型转换与空值规则，不要上传原值。", "Check value conversions and null handling without uploading raw values."); break;
            case "LEASE_LOST": warn("核对租约及当前代次，不要手动解除目标锁。", "Verify the lease and current generation. Do not release target locks manually."); break;
            case "UPSERT_DUPLICATE_KEY": case "LOOKUP_DUPLICATE_KEY": warn("核对键唯一性与匹配规则，勿直接删除重复数据。", "Check key uniqueness and matching rules without deleting duplicate data."); break;
            default:
                if (code.endsWith("_EXCEEDED")) warn("核对触发的资源或行数限制，不要直接放宽预算。", "Check which resource or row limit was reached before changing budgets.");
        }
    }
}
