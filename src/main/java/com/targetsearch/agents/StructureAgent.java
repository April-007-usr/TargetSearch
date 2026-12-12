package com.targetsearch.agents;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.tools.StructureToolExecutor;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallLimitBehavior;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 第三章三节：实查清单、模型缺口分析、预测/同源替代证据状态。
 * 消费采集快照，模型可按需调用已绑定工具；不更新任务，不自动重试模型。
 * 同步入口由独立协调线程调用，不能放在llmExecutor中等待本服务。
 */
@Component
public class StructureAgent {
    private static final Logger log = LoggerFactory.getLogger(StructureAgent.class);
    private static final String EVIDENCE_ID = "[A-Za-z][A-Za-z0-9-]*\\s*[:：]\\s*[A-Za-z0-9_-]+";
    private static final Pattern REFERENCES = Pattern.compile("[\\[［【]\\s*(" + EVIDENCE_ID
            + "(?:\\s*[,，;；、]\\s*" + EVIDENCE_ID + ")*)\\s*[\\]］】]");
    private static final Pattern NUMERIC = Pattern.compile("[\\[［【]\\s*\\d+(?:\\s*[,，;；、-]\\s*\\d+)*\\s*[\\]］】]");
    private static final Pattern PDB_ID = Pattern.compile("(?:[1-9][a-z0-9]{3}|pdb_[a-z0-9]{8})");
    private static final int RECORD_BUDGET = 24_000;
    private static final Map<String, List<String>> FIELDS = Map.of(
            "summary", List.of("title", "experimental_method", "number_of_entities", "release_date"),
            "experiment", List.of("experimental_method", "experimental_method_classification", "resolution", "r_factor", "r_free"),
            "ligandMonomers", List.of("chem_comp_id", "chem_comp_name", "chemical_name", "molecule_name", "chain_id", "number_of_copies"),
            "publications", List.of("title", "doi", "pubmed_id", "journal_info", "year"));
    private static final Map<String, String> ENDPOINTS = Map.of("summary", "summary", "experiment", "experiment",
            "ligandMonomers", "ligand_monomers", "publications", "publications");
    private static final List<String> PARTS = List.of("summary", "experiment", "ligandMonomers", "publications");
    private final ExecutorService executor;
    private final ChatClient chat;
    private final String model;
    private final String userPrompt;
    private final String framework;
    private final JsonMapper json = JsonMapper.builder().build();
    private final JsonNode guide;
    private final StructureToolExecutor tools;
    private final Duration budget;

    public StructureAgent(@Qualifier("llmExecutor") ExecutorService executor, ChatClient.Builder builder,
            @Value("classpath:prompts/third_structure/analysis-system.txt") Resource system,
            @Value("classpath:prompts/third_structure/analysis-user.txt") Resource user,
            @Value("classpath:prompts/third_structure/chapter-framework.txt") Resource framework,
            @Value("classpath:prompts/third_structure/evidence-methods.json") Resource methods,
            @Value("${spring.ai.deepseek.chat.model}") String model, StructureToolExecutor tools,
            @Value("${research.structure-agent.budget:PT120S}") Duration budget) throws IOException {
        if (budget.isNegative() || budget.isZero() || budget.compareTo(Duration.ofMinutes(5)) > 0)
            throw new IllegalArgumentException("结构Agent预算必须大于0且不超过5分钟");
        this.executor = executor;
        this.chat = builder.clone().defaultSystem(system.getContentAsString(StandardCharsets.UTF_8)).build();
        this.userPrompt = user.getContentAsString(StandardCharsets.UTF_8);
        this.framework = framework.getContentAsString(StandardCharsets.UTF_8).strip();
        this.guide = json.readTree(methods.getContentAsString(StandardCharsets.UTF_8));
        this.model = model;
        this.tools = tools;
        this.budget = budget;
    }

    /** 直接分析结构采集结果，不修改原始CollectionResult及其来源。 */
    public Analysis analyze(CollectionResult collected) { return analyze(collected, () -> false); }

    public Analysis analyze(CollectionResult collected, BooleanSupplier cancelled) {
        Objects.requireNonNull(collected, "collected不能为空");
        return analyze(collected.requestId(), collected.identity(), collected.sources(), cancelled);
    }

    public Analysis analyze(String requestId, Identity identity, List<SourceResult> sources) {
        return analyze(requestId, identity, sources, () -> false);
    }

    public Analysis analyze(String requestId, Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(identity, "identity不能为空；未核验身份不能分析结构");
        Objects.requireNonNull(sources, "sources不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        if (identity.taxonId() != 9606 || !identity.reviewed()) throw new IllegalArgumentException("需要已核验的人类reviewed身份");
        checkCancelled(cancelled);
        long start = System.nanoTime();
        Prepared evidence = prepare(identity, sources, cancelled);
        StructureToolExecutor.Session session = tools.open(requestId, identity, sources, cancelled);
        SectionAnalysis table = new SectionAnalysis("3.1", "3.1 实验结构检索与清单", "COMPLETED", evidence.table(),
                elapsed(start), "清单由程序依据已采集数据生成；不代表所有来源均完整", List.of());
        SectionAnalysis interpretation = evidence.hasStructureSource()
                ? submit(requestId, evidence, session, cancelled)
                : failed("FAILED", "未提供RCSB或PDBe结构来源，未调用模型", 0, evidence.coverage());
        checkCancelled(cancelled);
        SectionAnalysis alternative = new SectionAnalysis("3.3", "3.3 预测模型与同源结构替代", "COMPLETED",
                evidence.alternative(), 0, "已说明替代路径适用性；预测与同源结构仍未采集", List.of());
        String answer = "第三章 PDB 结构实查\n\n" + table.title() + "\n" + table.answer();
        if ("COMPLETED".equals(interpretation.status())) answer += "\n\n" + interpretation.title() + "\n" + interpretation.answer();
        else answer += "\n\n" + interpretation.title() + "\n" + interpretation.message();
        answer += "\n\n" + alternative.title() + "\n" + alternative.answer();
        return new Analysis(interpretation.status(), answer, elapsed(start), "COMPLETED".equals(interpretation.status())
                ? "第三章三个小节已生成；采集完整性与替代来源缺口分别披露"
                : "结构缺口分析未完成，已保留结构清单与替代来源说明；未自动重试", coverage(evidence, session),
                List.of(table, interpretation, alternative), guide.deepCopy(), session.evidence());
    }

    private SectionAnalysis submit(String requestId, Prepared evidence, StructureToolExecutor.Session session, BooleanSupplier cancelled) {
        Future<SectionAnalysis> future;
        long deadline = System.nanoTime() + budget.toNanos();
        try { future = executor.submit(() -> callModel(requestId, evidence, session, cancelled)); }
        catch (RejectedExecutionException error) {
            return failed("FAILED", "分析线程池繁忙或已关闭，未调用模型", 0, evidence.coverage());
        }
        try {
            while (true) {
                checkCancelled(cancelled);
                if (System.nanoTime() >= deadline) return failed("TIMED_OUT", "结构Agent超过总预算，已停止后续调用", 0, evidence.coverage());
                if (executor.isShutdown() && !future.isDone()) return failed("FAILED", "分析线程池已关闭，分析未完成", 0, evidence.coverage());
                try { return future.get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException ignored) { /* 等待期间仍响应逻辑取消与线程池关闭。 */ }
                catch (ExecutionException error) {
                    if (error.getCause() instanceof CancellationException cancellation) throw cancellation;
                    return failed("FAILED", "分析任务执行异常，未自动重试", 0, evidence.coverage());
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException("结构分析协调线程被中断");
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    private SectionAnalysis callModel(String requestId, Prepared evidence, StructureToolExecutor.Session session, BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        long start = System.nanoTime();
        String status = "FAILED", finishReason = "NOT_RETURNED";
        log.info("结构分析开始 taskId={} section=3.2 thread={}", requestId, Thread.currentThread().getName());
        try {
            ObjectNode context = (ObjectNode) json.readTree(evidence.context());
            context.set("toolAvailability", session.availability());
            // 每次分析独立计数；禁止从全局解析器回退调用本节未提供的工具。
            var manager = DefaultToolCallingManager.builder().maxTotalToolCalls(session.maxCalls())
                    .maxCallsPerTool(session.maxCalls()).onLimitExceeded(ToolCallLimitBehavior.THROW)
                    .resolutionFallbackEnabled(false).toolExecutionExceptionProcessor(new DefaultToolExecutionExceptionProcessor(true)).build();
            var callbacks = session.callbacks();
            log.info("结构Agent提供工具 taskId={} section=3.2 model={} selection=MODEL_DECIDES toolCount={} toolNames={} providedRecords={}",
                    requestId, model, callbacks.length, Arrays.stream(callbacks).map(callback -> callback.getToolDefinition().name()).toList(),
                    evidence.coverage().stream().mapToInt(InputCoverage::providedRecords).sum());
            var response = chat.prompt().options(DeepSeekChatOptions.builder().model(model).maxTokens(2200).disableThinking())
                    .toolCallbacks(callbacks).advisors(ToolCallingAdvisor.builder().toolCallingManager(manager).build())
                    .user(spec -> spec.text(userPrompt).param("chapterFramework", framework).param("evidence", context.toString())
                            .param("allowedEvidenceIds", String.join("、", new TreeSet<>(evidence.references()))))
                    .call().chatResponse();
            checkCancelled(cancelled);
            if (response == null || response.getResult() == null) throw new InvalidAnswer("模型未返回回答");
            finishReason = String.valueOf(response.getResult().getMetadata().getFinishReasonCategory());
            if (session.limitReached() && (response.getResult().getOutput().hasToolCalls()
                    || response.getResult().getMetadata().getFinishReasonCategory() != FinishReasonCategory.COMPLETED))
                throw new StructureToolExecutor.ToolBudgetExceeded("结构工具调用次数达到上限");
            if (response.getResult().getMetadata().getFinishReasonCategory() != FinishReasonCategory.COMPLETED)
                throw new InvalidAnswer("模型输出被截断或未正常结束");
            String text = response.getResult().getOutput().getText();
            if (text == null || text.isBlank()) throw new InvalidAnswer("模型回答为空");
            String answer = normalizeReferences(text, session.references(evidence.references()));
            status = "COMPLETED";
            log.info("结构分析完成 taskId={} section=3.2 elapsedMs={}", requestId, elapsed(start));
            return new SectionAnalysis("3.2", "3.2 结构缺口与SBDD机会", "COMPLETED", answer.strip(), elapsed(start),
                    "结构Agent分析已完成；引用校验不替代科学内容审核", coverage(evidence, session));
        } catch (CancellationException error) {
            status = "CANCELLED";
            log.info("结构分析取消 taskId={} section=3.2 elapsedMs={}", requestId, elapsed(start));
            throw error;
        } catch (RuntimeException error) {
            checkCancelled(cancelled);
            boolean timeout = false;
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException
                        || cause instanceof io.netty.handler.timeout.TimeoutException) timeout = true;
            }
            status = timeout ? "TIMED_OUT" : "FAILED";
            log.warn("结构分析失败 taskId={} section=3.2 errorType={} validationReason={}", requestId,
                    error.getClass().getSimpleName(), error instanceof InvalidAnswer ? error.getMessage() : "模型调用异常");
            return failed(timeout ? "TIMED_OUT" : "FAILED", timeout ? "结构模型分析超时；已保留清单，未自动重试"
                    : error instanceof InvalidAnswer ? error.getMessage() + "；已保留清单，未自动重试"
                    : toolLimit(error) ? "结构工具调用次数达到上限，已保留工具结果；未自动重试"
                    : "模型调用失败；已保留清单，请检查模型配置、额度或网络。未自动重试", elapsed(start), coverage(evidence, session));
        } finally {
            var summary = session.summary();
            log.info("结构Agent回路摘要 taskId={} section=3.2 status={} finishReason={} toolCallAttempts={} toolResults={} cacheHits={} elapsedMs={}",
                    requestId, status, finishReason, summary.attempts(), summary.results(), summary.cacheHits(), elapsed(start));
            if (status.equals("COMPLETED") && summary.attempts() == 0)
                log.info("结构Agent未执行工具 taskId={} section=3.2 reason=MODEL_ANSWERED_WITHOUT_TOOL_EXECUTION selection=MODEL_DECIDES；本轮直接依据已有证据生成回答，当前模式允许零次工具调用", requestId);
        }
    }

    private List<InputCoverage> coverage(Prepared evidence, StructureToolExecutor.Session session) {
        List<InputCoverage> result = new ArrayList<>(evidence.coverage());
        result.addAll(session.coverage());
        return List.copyOf(result);
    }

    private boolean toolLimit(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause())
            if (cause instanceof StructureToolExecutor.ToolBudgetExceeded || cause.getClass().getSimpleName().contains("ToolCallLimit")) return true;
        return false;
    }

    private record Prepared(String context, Set<String> references, List<InputCoverage> coverage, String table, String alternative,
            boolean hasStructureSource) {}
    private record Detail(int index, JsonNode state, JsonNode data) {}

    /** 结构来源的FAILED可能携带有效分页/详情，是否可用按条目及各详情接口判断。 */
    private Prepared prepare(Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
        SourceResult rcsb = unique(sources, "rcsb"), pdbe = unique(sources, "pdbe");
        ObjectNode context = json.createObjectNode().put("sectionId", "3.2").put("identityEvidenceId", "identity:verified");
        context.set("identity", json.valueToTree(identity));
        context.set("interpretationGuide", guide);
        context.put("predictionAndHomologyStatus", "NOT_COLLECTED：本模块未采集AlphaFold、ESM或同源结构，不能声称已取得替代证据");
        Set<String> references = new TreeSet<>(Set.of("identity:verified", "methods:interpretation"));
        List<InputCoverage> coverage = new ArrayList<>();
        var inputs = context.putArray("sources");
        Set<String> matchedIds = new HashSet<>();
        if (rcsb != null) rcsb.records().forEach(row -> matchedIds.add(canonical(row.path("identifier").asText())));
        matchedIds.remove("");
        Map<String, Detail> byId = details(pdbe, matchedIds);
        StringBuilder table = new StringBuilder();
        if (rcsb == null || rcsb.records().isEmpty()) {
            boolean noHits = rcsb != null && rcsb.status() == SourceStatus.NO_HITS && rcsb.complete() && rcsb.total() == 0;
            table.append(noHits ? "本次UniProt交叉引用查询未命中实验结构条目[rcsb:status]。不据此断言全领域不存在结构。"
                    : rcsb == null ? "未提供RCSB清单，无法判断实验结构是否命中。"
                    : "本次未取得可用的RCSB条目清单，不能将查询失败或未完成解释为没有结构[rcsb:status]。");
        } else {
            if (!rcsb.complete()) table.append("RCSB清单尚未完整获取，以下仅列出已采集条目。[rcsb:status]\n\n");
            table.append("PDB编号与证据 | 实验方法 | 分辨率（原始值，Å） | 非聚合物配体 | 论文DOI | 详情状态\n")
                    .append("--- | --- | --- | --- | --- | ---\n");
            for (int i = 0; i < rcsb.records().size(); i++) {
                checkCancelled(cancelled);
                String id = rcsb.records().get(i).path("identifier").asText();
                Detail detail = byId.get(canonical(id));
                JsonNode data = detail == null ? json.createObjectNode() : detail.data();
                String ref = detail != null && hasUsablePart(detail) ? "[pdbe:" + (detail.index() + 1) + "]" : "";
                table.append(cell(id)).append("[rcsb:").append(i + 1).append("]").append(ref).append(" | ")
                        .append(values(data.path("summary"), "experimental_method", "未返回" )).append(" | ")
                        .append(values(data.path("experiment"), "resolution", "未提供/不适用")).append(" | ")
                        .append(values(data.path("ligandMonomers"), "chem_comp_id", optionalEmpty(detail, "ligand_monomers"))).append(" | ")
                        .append(values(data.path("publications"), "doi", optionalEmpty(detail, "publications"))).append(" | ")
                        .append(detail == null ? "未取得详情（缺口）" : cell(detail.state().path("status").asText("UNKNOWN")))
                        .append('\n');
            }
            table.append("\n清单仅覆盖已采集条目；未提供/不适用不等于零分辨率。配体列表不能直接判定apo/holo或药理功能；"
                    + "单元格过长时省略显示，完整字段见原始采集JSON。[rcsb:status]");
        }
        for (SourceResult source : Arrays.asList(rcsb, pdbe)) {
            if (source == null) continue;
            String name = source.source();
            references.add(name + ":status");
            ObjectNode input = inputs.addObject().put("source", name).put("statusEvidenceId", name + ":status")
                    .put("status", source.status().name()).put("collectionComplete", source.complete())
                    .put("reportedTotal", source.total()).put("collectedRecords", source.records().size());
            input.set("collectionLimitations", bounded(json.valueToTree(source.limitations()), new ArrayList<>(), "limitations"));
            ObjectNode stats = json.createObjectNode().put("scope", "collected_records_only")
                    .put("recordCount", source.records().size()).put("collectionComplete", source.complete()).put("officialTotal", source.total());
            var records = input.putArray("records");
            int budget = RECORD_BUDGET, summarized = 0;
            boolean reduced = false;
            for (int i = 0; i < source.records().size(); i++) {
                checkCancelled(cancelled);
                JsonNode original = source.records().get(i);
                ObjectNode projected;
                if (name.equals("rcsb")) {
                    String id = original.path("identifier").asText();
                    if (!PDB_ID.matcher(id.toLowerCase(Locale.ROOT)).matches()) continue;
                    projected = json.createObjectNode().put("identifier", id);
                } else {
                    Detail detail = byId.get(canonical(original.path("pdbId").asText()));
                    if (detail == null || detail.index() != i || !hasUsablePart(detail)) continue;
                    projected = (ObjectNode) detail.data().deepCopy();
                    projected.set("datasets", detail.state().path("metadata").path("datasets").deepCopy());
                    projected.put("entryStatus", detail.state().path("status").asText());
                    projected.put("entryComplete", detail.state().path("complete").asBoolean());
                }
                summarized++;
                String id = name + ":" + (i + 1);
                ObjectNode wrapper = json.createObjectNode().put("evidenceId", id);
                wrapper.set("data", projected);
                int length = wrapper.toString().length();
                if (length > budget) continue;
                budget -= length;
                records.add(wrapper);
                references.add(id);
                reduced |= projected.has("projectionLimits");
            }
            stats.put("validatedRecords", summarized).put("providedRecords", records.size());
            input.put("summaryEvidenceId", name + ":summary").set("statistics", stats);
            boolean limited = records.size() < source.records().size() || reduced;
            input.put("providedRecords", records.size()).put("modelInputLimited", limited).put("fieldsReduced", true)
                    .put("selectionMethod", "按原始记录顺序在24000字符预算内选取；编号始终对应原始records位置，不据样本判断全局缺口");
            references.add(name + ":summary");
            coverage.add(new InputCoverage(name, source.records().size(), records.size(), false,
                    limited, summarized, true, stats));
        }
        context.set("allowedEvidenceIds", json.valueToTree(references));
        return new Prepared(context.toString(), Set.copyOf(references), List.copyOf(coverage), table.toString(),
                alternativeStatus(rcsb), rcsb != null || pdbe != null);
    }

    /** 当前未接入替代来源，按实际检索状态说明适用性，不让模型填造替代证据。 */
    private String alternativeStatus(SourceResult rcsb) {
        if (rcsb == null) return "未提供RCSB检索结果，无法确认是否需要无实验结构时的替代路径。"
                + "本次尚未取得AlphaFold/ESM预测模型与同源家族结构，替代分析未完成。";
        if (!rcsb.records().isEmpty()) return "本次RCSB检索已命中实验结构条目，因此尚不触发“无实验结构时”的替代条件。[rcsb:status]\n\n"
                + "本次未采集AlphaFold/ESM预测模型与同源家族结构，本节不提供未经核验的替代模型或模板。";
        if (rcsb.status() == SourceStatus.NO_HITS && rcsb.complete() && rcsb.total() == 0) {
            return "本次完整UniProt交叉引用检索未命中实验结构条目，需进入预测模型及同源结构替代路径；结论仅限本次检索范围。[rcsb:status]\n\n"
                    + "[推断]后续替代用途需基于可追溯的AlphaFold/ESM预测模型和同源家族结构，并分别核验目标映射、同源关系及适用的质量信息。"
                    + "本次尚未取得这两类证据，替代分析未完成；不能提供模型/模板编号、置信度或基于替代结构的口袋结论。";
        }
        return "本次实验结构检索失败或未完整完成，尚不能确认是否无PDB命中，不能据此启动“无实验结构”的替代判断。[rcsb:status]\n\n"
                + "本次尚未取得AlphaFold/ESM预测模型与同源家族结构，替代分析未完成。";
    }

    /** 将汇总metadata的recordStartIndex映射回原始pdbe.records，不根据数组完成顺序猜测。 */
    private Map<String, Detail> details(SourceResult source, Set<String> matchedIds) {
        Map<String, Detail> result = new HashMap<>();
        if (source == null) return result;
        for (JsonNode state : source.metadata().path("entries")) {
            int index = state.path("recordStartIndex").asInt(0) - 1;
            if (index < 0 || index >= source.records().size() || state.path("recordCount").asInt() != 1) continue;
            JsonNode raw = source.records().get(index);
            String id = canonical(raw.path("pdbId").asText());
            if (!matchedIds.contains(id) || !id.equals(canonical(state.path("rcsbIdentifier").asText()))) continue;
            ObjectNode data = json.createObjectNode().put("pdbId", raw.path("pdbId").asText());
            List<String> limits = new ArrayList<>();
            for (String field : PARTS) {
                JsonNode status = state.path("metadata").path("datasets").path(ENDPOINTS.get(field));
                String value = status.path("status").asText();
                JsonNode rows = raw.path(field);
                if (status.path("complete").asBoolean() && rows.isArray()
                        && ("SUCCESS".equals(value) || "NO_HITS".equals(value) && rows.isEmpty())) {
                    var projected = data.putArray(field);
                    int count = 0;
                    for (JsonNode row : rows) {
                        if (++count > 16) { limits.add(field + "：超过16条，仅提供前16条"); break; }
                        ObjectNode item = projected.addObject();
                        for (String key : FIELDS.get(field)) if (row.has(key)) item.set(key, bounded(row.path(key), limits, field + "." + key));
                    }
                }
            }
            if (!limits.isEmpty()) data.set("projectionLimits", json.valueToTree(limits));
            result.put(id, new Detail(index, state, data));
        }
        return result;
    }

    private boolean hasUsablePart(Detail detail) {
        return PARTS.stream().anyMatch(field -> detail.data().path(field).isArray() && !detail.data().path(field).isEmpty());
    }

    private JsonNode bounded(JsonNode value, List<String> limits, String path) {
        if (value.isString() && value.asText().length() > 600) {
            limits.add(path + "：超长字段已省略");
            return json.getNodeFactory().stringNode("[超长字段已省略，见原始数据]");
        }
        if (value.isArray()) {
            var array = json.createArrayNode();
            for (int i = 0; i < Math.min(16, value.size()); i++) array.add(bounded(value.get(i), limits, path));
            if (value.size() > 16) limits.add(path + "：超过16项，仅提供前16项");
            return array;
        }
        if (value.isObject()) {
            ObjectNode object = json.createObjectNode();
            int count = 0;
            for (var entry : value.properties()) {
                if (++count > 16) { limits.add(path + "：超过16字段，仅提供前16字段"); break; }
                object.set(entry.getKey(), bounded(entry.getValue(), limits, path + "." + entry.getKey()));
            }
            return object;
        }
        return value.deepCopy();
    }

    private SourceResult unique(List<SourceResult> sources, String name) {
        List<SourceResult> matches = sources.stream().filter(s -> name.equals(s.source())).toList();
        if (matches.size() > 1) throw new IllegalArgumentException("结构来源重复：" + name);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private String values(JsonNode rows, String field, String absent) {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode row : rows) {
            JsonNode value = row.path(field);
            if (value.isArray()) value.forEach(item -> { if (!item.isNull() && !item.asText().isBlank()) values.add(item.asText()); });
            else if (!value.isMissingNode() && !value.isNull() && !value.asText().isBlank()) values.add(value.asText());
        }
        return values.isEmpty() ? absent : cell(String.join("；", values));
    }

    private String optionalEmpty(Detail detail, String endpoint) {
        return detail != null && "NO_HITS".equals(detail.state().path("metadata").path("datasets").path(endpoint).path("status").asText())
                ? "本接口未返回记录" : "未提供/缺口";
    }

    private String cell(String value) {
        String safe = value.replace('|', '／').replaceAll("[\\r\\n\\t]", " ");
        return safe.length() > 240 ? safe.substring(0, 240) + "…（显示省略）" : safe;
    }

    private static String canonical(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        if (!PDB_ID.matcher(lower).matches()) return "";
        return lower.length() == 4 ? "pdb_0000" + lower : lower;
    }

    private static class InvalidAnswer extends RuntimeException { InvalidAnswer(String reason) { super(reason); } }

    private String normalizeReferences(String answer, Set<String> allowed) {
        if (NUMERIC.matcher(answer).find()) throw new InvalidAnswer("模型使用了无法映射的数字引用，应输出本次证据ID");
        var matcher = REFERENCES.matcher(answer);
        StringBuilder normalized = new StringBuilder();
        boolean citedStructure = false;
        while (matcher.find()) {
            StringBuilder replacement = new StringBuilder();
            for (String item : matcher.group(1).split("\\s*[,，;；、]\\s*")) {
                String id = item.replaceAll("\\s+", "").replace('：', ':');
                if (!allowed.contains(id)) throw new InvalidAnswer("模型引用了未提供的证据编号：" + id.substring(0, Math.min(64, id.length())));
                if (id.startsWith("rcsb:") || id.startsWith("pdbe:") || id.startsWith("structure-tools:")) citedStructure = true;
                replacement.append('[').append(id).append(']');
            }
            matcher.appendReplacement(normalized, java.util.regex.Matcher.quoteReplacement(replacement.toString()));
        }
        matcher.appendTail(normalized);
        if (!citedStructure) throw new InvalidAnswer("模型未关联本次结构证据ID，不能仅引用身份或方法定义");
        return normalized.toString();
    }

    private SectionAnalysis failed(String status, String message, long elapsed, List<InputCoverage> coverage) {
        return new SectionAnalysis("3.2", "3.2 结构缺口与SBDD机会", status, "", elapsed, message, coverage);
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("结构分析已取消");
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
