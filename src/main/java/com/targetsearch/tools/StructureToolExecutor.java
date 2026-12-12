package com.targetsearch.tools;

import com.targetsearch.client.PdbeClient;
import com.targetsearch.client.RcsbClient;
import com.targetsearch.model.collection.CollectionResult.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 将已实现的客户端绑定成每次调研独立的工具会话；HTTP仍由sourceExecutor执行。 */
@Component
public class StructureToolExecutor {
    private static final Logger log = LoggerFactory.getLogger(StructureToolExecutor.class);
    private static final List<String> ENABLED = List.of(StructureToolCatalog.SEARCH_EXPERIMENTAL_STRUCTURES,
            StructureToolCatalog.GET_PDB_DETAILS);
    private final RcsbClient rcsb;
    private final PdbeClient pdbe;
    private final StructureToolCatalog catalog;
    private final ExecutorService executor;
    private final int maxCalls;
    private final Duration timeout;
    private final JsonMapper json = JsonMapper.builder().build();
    public record CallSummary(int attempts, int results, int cacheHits) {}

    public StructureToolExecutor(RcsbClient rcsb, PdbeClient pdbe, StructureToolCatalog catalog,
            @Qualifier("sourceExecutor") ExecutorService executor,
            @Value("${research.structure-agent.max-tool-calls:6}") int maxCalls,
            @Value("${research.structure-agent.tool-timeout:PT25S}") Duration timeout) {
        if (maxCalls < 1 || maxCalls > 12 || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("结构工具配置无效：调用数1至12，超时大于0且不超过60秒");
        this.rcsb = rcsb; this.pdbe = pdbe; this.catalog = catalog; this.executor = executor;
        this.maxCalls = maxCalls; this.timeout = timeout;
    }

    public Session open(String taskId, Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
        return new Session(taskId, identity, List.copyOf(sources), cancelled);
    }

    public final class Session {
        private final String taskId;
        private final Identity identity;
        private final List<SourceResult> snapshot;
        private final BooleanSupplier cancelled;
        private final Set<String> candidates = new HashSet<>();
        private final List<JsonNode> records = new ArrayList<>();
        private final List<RequestAudit> requests = new ArrayList<>();
        private int calls;
        private int attempts;
        private boolean complete = true, limited;

        private Session(String taskId, Identity identity, List<SourceResult> snapshot, BooleanSupplier cancelled) {
            this.taskId = Objects.requireNonNull(taskId); this.identity = Objects.requireNonNull(identity);
            this.snapshot = snapshot; this.cancelled = Objects.requireNonNull(cancelled);
            snapshot.stream().filter(s -> s.source().equals("rcsb")).flatMap(s -> s.records().stream())
                    .forEach(row -> candidates.add(canonical(row.path("identifier").asText())));
            candidates.remove("");
        }

        public int maxCalls() { return maxCalls; }
        public synchronized boolean limitReached() { return calls >= maxCalls; }
        public synchronized CallSummary summary() {
            return new CallSummary(attempts, records.size(),
                    (int) records.stream().filter(record -> record.path("cached").asBoolean()).count());
        }

        public ToolCallback[] callbacks() {
            return ENABLED.stream().map(name -> new ToolCallback() {
                @Override public ToolDefinition getToolDefinition() { return catalog.require(name).toSpringAiDefinition(); }
                @Override public String call(String input) { return loggedCall(name, input); }
            }).toArray(ToolCallback[]::new);
        }

        public ObjectNode availability() {
            ObjectNode result = json.createObjectNode();
            result.set("enabled", json.valueToTree(ENABLED));
            result.set("unavailable", json.valueToTree(catalog.definitions().stream().map(ModelToolDefinition::name)
                    .filter(name -> !ENABLED.contains(name)).toList()));
            return result.put("maxToolCalls", maxCalls).put("toolTimeoutMs", timeout.toMillis())
                    .put("note", "仅enabled中的工具可以调用；预测模型、同源序列检索及StepSearch尚未接通，不能声称已搜索这些来源。");
        }

        /** 在取消/预算检查之前记录入口，finally保证每个调用尝试都有终结日志。 */
        private synchronized String loggedCall(String name, String input) {
            int call = ++attempts;
            long started = System.nanoTime();
            String status = "FAILED", reason = "UNEXPECTED_ERROR", errorType = "-", evidenceId = "-", target = "-";
            boolean cached = false, resultComplete = false;
            log.info("结构工具开始 taskId={} tool={} call={} thread={}", taskId, name, call, Thread.currentThread().getName());
            try {
                String output = execute(name, input, call);
                JsonNode result = json.readTree(output);
                status = result.path("status").asText("FAILED");
                reason = result.path("reason").asText("NONE");
                errorType = result.path("errorType").asText("-");
                evidenceId = result.path("evidenceId").asText("-");
                cached = result.path("cached").asBoolean();
                resultComplete = result.path("complete").asBoolean();
                // 只记录通过Schema、当前身份及候选范围校验的编号，不输出模型原始参数。
                target = result.path("arguments").path("uniprotAccession").asText(
                        result.path("arguments").path("pdbId").asText("-"));
                return output;
            } catch (CancellationException error) {
                status = "CANCELLED"; reason = "CANCELLED"; errorType = error.getClass().getSimpleName();
                throw error;
            } catch (ToolBudgetExceeded error) {
                status = "REJECTED"; reason = "CALL_LIMIT"; errorType = error.getClass().getSimpleName();
                throw error;
            } catch (RuntimeException error) {
                errorType = error.getClass().getSimpleName();
                throw error;
            } finally {
                var event = status.equals("FAILED") || status.equals("REJECTED") || status.equals("SUCCESS") && !resultComplete
                        ? log.atWarn() : log.atInfo();
                event.log("结构工具结束 taskId={} tool={} call={} target={} evidenceId={} status={} complete={} cached={} reason={} errorType={} thread={} elapsedMs={}",
                        taskId, name, call, target, evidenceId, status, resultComplete, cached, reason, errorType,
                        Thread.currentThread().getName(), elapsed(started));
            }
        }

        /** 当前两个工具串行执行，固定证据编号；不同任务的会话不共享候选或结果。 */
        private String execute(String name, String input, int call) {
            checkCancelled();
            if (++calls > maxCalls) throw new ToolBudgetExceeded("结构工具调用次数达到上限");
            int index = records.size() + 1;
            String evidenceId = "structure-tools:" + index;
            long started = System.nanoTime();
            ObjectNode arguments = json.createObjectNode();
            SourceResult result;
            boolean cached = false;
            String reason = "NONE", errorType = "-";
            try {
                arguments = validate(name, input);
                if (name.equals(StructureToolCatalog.SEARCH_EXPERIMENTAL_STRUCTURES)) {
                    if (!identity.uniprotAccession().equals(arguments.path("uniprotAccession").asText()))
                        throw new IllegalArgumentException("工具只允许查询当前任务已核验的UniProt身份");
                    result = snapshot.stream().filter(s -> s.source().equals("rcsb") && s.complete()
                            && Set.of(SourceStatus.SUCCESS, SourceStatus.NO_HITS).contains(s.status())).findFirst().orElse(null);
                    cached = result != null;
                    if (result == null) result = query(name, call, identity.uniprotAccession(),
                            () -> rcsb.collect(identity.uniprotAccession(), cancelled));
                    result.records().forEach(row -> candidates.add(canonical(row.path("identifier").asText())));
                    candidates.remove("");
                } else {
                    String requestedId = arguments.path("pdbId").asText();
                    String id = canonical(requestedId);
                    if (!candidates.contains(id)) throw new IllegalArgumentException("PDB编号不在本次RCSB候选清单内");
                    result = cachedDetail(id);
                    cached = result != null;
                    if (result == null) result = query(name, call, requestedId, () -> pdbe.collect(requestedId, cancelled));
                }
            } catch (CancellationException error) { throw error; }
            catch (IllegalArgumentException error) {
                // 不持久化未通过校验的原始参数，也不回显任意异常正文。
                arguments = json.createObjectNode();
                reason = "INVALID_ARGUMENT"; errorType = error.getClass().getSimpleName();
                result = failure(name, "工具参数、任务身份或候选范围校验未通过，未执行外部查询");
            } catch (RuntimeException error) {
                checkCancelled();
                reason = error instanceof ToolTimeout ? "TIMEOUT"
                        : error instanceof RejectedExecutionException ? "EXECUTOR_REJECTED" : "EXECUTION_FAILED";
                errorType = error.getClass().getSimpleName();
                result = failure(name, "工具执行失败或超时（" + error.getClass().getSimpleName() + "），未自动重试");
            }
            checkCancelled();
            if (reason.equals("NONE") && !result.complete()) reason = result.status() == SourceStatus.FAILED ? "SOURCE_FAILED" : "SOURCE_INCOMPLETE";
            ObjectNode record = json.createObjectNode().put("evidenceId", evidenceId).put("toolName", name)
                    .put("call", call).put("reason", reason).put("errorType", errorType)
                    .put("status", result.status().name()).put("complete", result.complete()).put("cached", cached)
                    .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            record.set("arguments", arguments.deepCopy());
            record.set("result", json.valueToTree(result));
            if (!result.requests().isEmpty()) record.put("requestStartIndex", requests.size() + 1).put("requestCount", result.requests().size());
            if (name.equals(StructureToolCatalog.GET_PDB_DETAILS) && arguments.has("pdbId"))
                record.putObject("_links").putObject("self").put("href", "https://www.ebi.ac.uk/pdbe/entry/pdb/" + lookup(arguments.path("pdbId").asText()));
            requests.addAll(result.requests());
            records.add(record);
            complete &= result.complete() && Set.of(SourceStatus.SUCCESS, SourceStatus.NO_HITS).contains(result.status());
            ObjectNode response = record.deepCopy();
            ((ObjectNode) response.path("result")).remove("requests");
            if (response.toString().length() > 24_000) {
                response.remove("result");
                response.put("modelInputLimited", true).put("message", "工具结果超过模型输入预算；原始结果已保留，本条证据在模型侧仅支持状态和缺口说明");
                limited = true;
            }
            response.put("citationRule", "可引用[" + evidenceId + "]；只有实际返回并提供给模型的字段可支持事实，失败/省略仅支持状态与缺口。");
            return response.toString();
        }

        private ObjectNode validate(String name, String input) {
            if (input == null || input.length() > 4096) throw new IllegalArgumentException();
            JsonNode args;
            try { args = json.readTree(input); }
            catch (tools.jackson.core.JacksonException error) { throw new IllegalArgumentException("工具参数不是有效JSON"); }
            JsonNode schema = catalog.require(name).parameters();
            if (!args.isObject()) throw new IllegalArgumentException();
            for (JsonNode field : schema.path("required")) if (!args.has(field.asText())) throw new IllegalArgumentException();
            for (var entry : args.properties()) {
                JsonNode property = schema.path("properties").path(entry.getKey());
                if (property.isMissingNode() || !entry.getValue().isString()
                        || !entry.getValue().asText().matches(property.path("pattern").asText())) throw new IllegalArgumentException();
            }
            return (ObjectNode) args.deepCopy();
        }

        private SourceResult query(String name, int call, String target, Supplier<SourceResult> query) {
            Future<SourceResult> future = executor.submit(() -> invokeClient(name, call, target, query));
            long end = System.nanoTime() + timeout.toNanos();
            try {
                while (true) {
                    checkCancelled();
                    if (executor.isShutdown() && !future.isDone()) throw new RejectedExecutionException();
                    long remaining = end - System.nanoTime();
                    if (remaining <= 0) throw new ToolTimeout();
                    try { return future.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS); }
                    catch (TimeoutException ignored) { }
                    catch (ExecutionException error) {
                        if (error.getCause() instanceof CancellationException cancellation) throw cancellation;
                        throw new IllegalStateException("结构客户端执行异常");
                    }
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); throw new CancellationException("结构工具等待被中断");
            } finally { if (!future.isDone()) future.cancel(true); }
        }

        private SourceResult invokeClient(String name, int call, String target, Supplier<SourceResult> query) {
            checkCancelled();
            long started = System.nanoTime();
            String status = "FAILED", errorType = "-";
            long recordCount = 0;
            boolean resultComplete = false;
            log.info("结构工具客户端开始 taskId={} tool={} call={} target={} thread={}",
                    taskId, name, call, target, Thread.currentThread().getName());
            try {
                SourceResult result = query.get();
                status = result.status().name(); resultComplete = result.complete(); recordCount = result.records().size();
                return result;
            } catch (CancellationException error) {
                status = "CANCELLED"; errorType = error.getClass().getSimpleName();
                throw error;
            } catch (RuntimeException error) {
                errorType = error.getClass().getSimpleName();
                throw error;
            } finally {
                var event = status.equals("FAILED") || status.equals("SUCCESS") && !resultComplete ? log.atWarn() : log.atInfo();
                event.log("结构工具客户端结束 taskId={} tool={} call={} target={} status={} complete={} records={} errorType={} thread={} elapsedMs={}",
                        taskId, name, call, target, status, resultComplete, recordCount, errorType, Thread.currentThread().getName(), elapsed(started));
            }
        }

        private SourceResult cachedDetail(String id) {
            for (SourceResult source : snapshot) if (source.source().equals("pdbe")) {
                for (JsonNode entry : source.metadata().path("entries")) {
                    if (!canonical(entry.path("rcsbIdentifier").asText()).equals(id) || !entry.path("complete").asBoolean()
                            || !entry.path("status").asText().equals("SUCCESS")) continue;
                    int index = entry.path("recordStartIndex").asInt() - 1;
                    if (index < 0 || index >= source.records().size()) continue;
                    JsonNode row = source.records().get(index);
                    if (!id.equals(canonical(row.path("pdbId").asText()))) continue;
                    JsonNode datasets = entry.path("metadata").path("datasets");
                    if (!datasets.isObject() || datasets.size() != 4) continue;
                    boolean valid = true;
                    for (JsonNode state : datasets) valid &= state.path("complete").asBoolean()
                            && Set.of("SUCCESS", "NO_HITS").contains(state.path("status").asText());
                    if (!valid) continue;
                    ObjectNode metadata = (ObjectNode) entry.path("metadata").deepCopy();
                    int start = entry.path("requestStartIndex").asInt(1) - 1;
                    int count = entry.path("requestCount").asInt(source.requests().size());
                    if (start < 0 || count < 0 || start + (long) count > source.requests().size()) continue;
                    for (JsonNode dataset : metadata.path("datasets")) {
                        if (dataset instanceof ObjectNode state && state.has("requestIndex")) {
                            int local = state.path("requestIndex").asInt() - start;
                            if (local < 1 || local > count) state.remove("requestIndex"); else state.put("requestIndex", local);
                        }
                    }
                    metadata.put("auditScope", "当前工具记录result.requests；缓存复用未产生新HTTP请求");
                    List<String> limitations = new ArrayList<>();
                    entry.path("limitations").forEach(value -> limitations.add(value.asText()));
                    return new SourceResult("pdbe", SourceStatus.SUCCESS, true, 1, List.of(row), metadata,
                            List.copyOf(source.requests().subList(start, start + count)), List.copyOf(limitations));
                }
            }
            return null;
        }

        public synchronized Set<String> references(Set<String> existing) {
            Set<String> result = new HashSet<>(existing);
            for (int i = 0; i < records.size(); i++) result.add("structure-tools:" + (i + 1));
            return Set.copyOf(result);
        }

        public synchronized List<SourceResult> evidence() {
            if (records.isEmpty()) return List.of();
            ObjectNode metadata = json.createObjectNode().put("recordUnit", "tool_call").put("executedCalls", records.size())
                    .put("maxToolCalls", maxCalls).put("modelInputLimited", limited)
                    .put("auditScope", "每条记录result.requests保留客户端原始索引；外层requestStartIndex定位汇总requests，cached=true表示未产生新请求");
            return List.of(new SourceResult("structure-tools", complete ? SourceStatus.SUCCESS : SourceStatus.FAILED, complete,
                    records.size(), records.stream().map(JsonNode::deepCopy).toList(), metadata, List.copyOf(requests),
                    complete ? List.of() : List.of("存在失败或未完整的结构工具调用；详见逐条结果，未自动重试")));
        }

        public synchronized List<InputCoverage> coverage() {
            if (records.isEmpty()) return List.of();
            return List.of(new InputCoverage("structure-tools", records.size(), records.size(), true, limited, records.size(), true,
                    json.createObjectNode().put("scope", "tool_calls_only").put("recordCount", records.size())));
        }

        private void checkCancelled() {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("结构工具已取消");
        }
    }

    private SourceResult failure(String name, String message) {
        return new SourceResult(name, SourceStatus.FAILED, false, -1, List.of(), json.createObjectNode(), List.of(), List.of(message));
    }

    private static String canonical(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        if (!lower.matches("(?:[1-9][a-z0-9]{3}|pdb_[a-z0-9]{8})")) return "";
        return lower.length() == 4 ? "pdb_0000" + lower : lower;
    }
    private static long elapsed(long started) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }
    private static String lookup(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        return lower.matches("pdb_0000[1-9][a-z0-9]{3}") ? lower.substring(8) : lower;
    }
    public static class ToolBudgetExceeded extends RuntimeException { public ToolBudgetExceeded(String message) { super(message); } }
    private static class ToolTimeout extends RuntimeException { }
}
