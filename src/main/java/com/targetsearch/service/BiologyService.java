package com.targetsearch.service;

import com.targetsearch.client.PubMedClient;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 第二步采集协调：共享身份/UniProt快照，并行统计年度发文量与检索候选论文，再查询实际题录和摘要。
 * 此同步入口应在workflowExecutor等上层线程执行，不能占用自身的sourceExecutor等待子任务。
 * 本类不重新核验身份、不调用模型、不更新任务状态；采集范围不等于完整的第二步报告。
 */
@Service
public class BiologyService {
    private static final Logger log = LoggerFactory.getLogger(BiologyService.class);
    private static final String ANNUAL = "pubmed-annual", SEARCH = "pubmed-search", DETAILS = "pubmed";
    private static final List<String> ORDER = List.of(ANNUAL, SEARCH, DETAILS);
    private static final int MAX_TERMS = 8;
    private final PubMedClient pubmed;
    private final ExecutorService executor;
    private final int maxPublications;
    private final Duration budget;
    private final JsonMapper json = JsonMapper.builder().build();

    public BiologyService(PubMedClient pubmed, @Qualifier("sourceExecutor") ExecutorService executor,
            @Value("${research.biology.max-publications:20}") int maxPublications,
            @Value("${research.biology.collection-budget:PT180S}") Duration budget) {
        if (maxPublications < 1 || maxPublications > 100) throw new IllegalArgumentException("biology.max-publications须为1至100");
        if (budget == null || budget.isZero() || budget.isNegative() || budget.compareTo(Duration.ofMinutes(5)) > 0)
            throw new IllegalArgumentException("biology.collection-budget须大于0且不超过5分钟");
        this.pubmed = pubmed; this.executor = executor; this.maxPublications = maxPublications; this.budget = budget;
    }

    /** identity须由上游核验；此便捷入口不包含HGNC/UniProt原始证据，完整工作流应使用collectAfterIdentity。 */
    public CollectionResult collect(Identity identity) {
        return collect(identity, UUID.randomUUID().toString(), () -> false);
    }

    public CollectionResult collect(Identity identity, String requestId, BooleanSupplier cancelled) {
        Objects.requireNonNull(identity, "identity不能为空");
        return collectAfterIdentity(identity.symbol(), requestId,
                new TargetIdentityResolver.Resolved(identity, List.of(), ""), cancelled);
    }

    public CollectionResult collectAfterIdentity(String target, String requestId,
            TargetIdentityResolver.Resolved resolved, BooleanSupplier cancelled) {
        Objects.requireNonNull(target, "target不能为空");
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(resolved, "resolved不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        long start = System.nanoTime();
        List<SourceResult> shared = List.copyOf(resolved.sources());
        Identity identity = resolved.identity();
        if (identity == null) return new CollectionResult(requestId, target, "IDENTITY_UNRESOLVED", null, elapsed(start),
                resolved.error(), shared, List.of("身份核验未通过，未启动生物学/文献采集。"), null);
        if (identity.taxonId() != 9606 || !identity.reviewed() || identity.uniprotAccession() == null
                || !identity.uniprotAccession().matches("[A-Z0-9]{6,10}") || !geneTerm(identity.symbol()))
            throw new IllegalArgumentException("生物学采集需要已核验的人类reviewed UniProt身份及有效标准基因符号");
        if (shared.stream().anyMatch(source -> ORDER.contains(source.source())))
            throw new IllegalArgumentException("共享身份快照不能包含本服务将采集的PubMed来源");
        ObjectNode plan = queryPlan(identity);
        String query = plan.path("query").asText();
        Map<String, SourceResult> results = new HashMap<>();
        CompletionService<SourceResult> completed = new ExecutorCompletionService<>(executor);
        Map<Future<SourceResult>, String> pending = new LinkedHashMap<>();
        boolean detailsHandled = false;
        String finalStatus = "FAILED";
        log.info("生物学采集开始 taskId={} target={} maxPublications={} budgetMs={} thread={}",
                requestId, identity.symbol(), maxPublications, budget.toMillis(), Thread.currentThread().getName());
        try {
            submit(ANNUAL, () -> pubmed.collectAnnualCounts(query, cancelled), requestId, cancelled, completed, pending, results);
            submit(SEARCH, () -> pubmed.search(query, maxPublications, cancelled), requestId, cancelled, completed, pending, results);
            while (!pending.isEmpty() || !detailsHandled) {
                checkCancelled(cancelled);
                boolean expired = System.nanoTime() - start >= budget.toNanos();
                if (expired || executor.isShutdown()) {
                    String reason = expired ? "COLLECTION_TIMEOUT" : "EXECUTOR_SHUTDOWN";
                    String message = expired ? "生物学采集达到总预算，本来源未完成" : "采集线程池已关闭，本来源未完成";
                    for (var entry : pending.entrySet()) {
                        Future<SourceResult> future = entry.getKey();
                        results.put(entry.getValue(), future.isDone() ? read(entry.getValue(), future, cancelled)
                                : failed(entry.getValue(), reason, message));
                        if (!future.isDone()) future.cancel(true);
                    }
                    pending.clear();
                }
                if (!detailsHandled && results.containsKey(SEARCH)) {
                    detailsHandled = true;
                    List<String> pmids = candidates(results.get(SEARCH));
                    if (!pmids.isEmpty()) {
                        if (expired || executor.isShutdown()) results.put(DETAILS, failed(DETAILS,
                                expired ? "COLLECTION_TIMEOUT" : "EXECUTOR_SHUTDOWN", "候选PMID已保留，详情采集未能启动"));
                        else if (pmids.size() > maxPublications || pmids.stream().anyMatch(id -> !id.matches("[1-9][0-9]{0,11}")))
                            results.put(DETAILS, failed(DETAILS, "INVALID_SEARCH_RECORDS", "候选PMID无效或超出本次数量上限，未执行详情请求"));
                        else submit(DETAILS, () -> pubmed.fetchDetails(pmids, cancelled), requestId, cancelled, completed, pending, results);
                    }
                }
                if (pending.isEmpty()) continue;
                Future<SourceResult> future = completed.poll(100, TimeUnit.MILLISECONDS);
                if (future == null) continue;
                String name = pending.remove(future);
                results.put(name, read(name, future, cancelled));
            }
            checkCancelled(cancelled);
            List<SourceResult> sources = new ArrayList<>(shared);
            for (String name : ORDER) if (results.containsKey(name)) sources.add(withPlan(results.get(name), plan));
            boolean complete = sources.stream().allMatch(source -> source.complete()
                    && (source.status() == SourceStatus.SUCCESS || source.status() == SourceStatus.NO_HITS));
            finalStatus = complete ? "COLLECTED" : "PARTIAL";
            List<String> limitations = new ArrayList<>(List.of(
                    "文献采集范围为共享HGNC/UniProt证据与PubMed年度统计、候选题录/摘要；采集本身不代表第二步已完成，需结合后续模型分析和补充工具证据阅读。",
                    "信号通路、组织分布、内源配体、KO/突变表型及家族对照尚未专门系统采集；已有UniProt记录仅提供其实际返回的内容。",
                    "检索采用标准符号及有界别名的Title/Abstract匹配，不限物种，但不自动映射同源基因；论文相关性、物种及别名歧义仍需核验。",
                    "年度数量来自同一检索式，不是候选摘要数量；跨年发表日期可能重复计数，失败年份不能填零。",
                    "按相关性排序的候选论文不代表完整文献库、高引Top10或已证实的生物学结论。"));
            if (plan.path("invalidAliases").asInt() + plan.path("limitedAliases").asInt() > 0)
                limitations.add("部分别名因格式或数量上限未纳入检索，详见各PubMed来源的metadata.biologyQuery。");
            if (!results.containsKey(DETAILS)) limitations.add("本次未取得候选PMID，未执行EFetch详情请求；不据此断言靶点没有生物学证据。");
            return new CollectionResult(requestId, identity.symbol(), finalStatus, identity, elapsed(start),
                    complete ? "已接入的生物学文献采集已完成；尚未执行模型分析"
                            : "生物学文献采集存在缺口，已保留成功数据及请求审计",
                    List.copyOf(sources), List.copyOf(limitations), null);
        } catch (InterruptedException error) {
            finalStatus = "CANCELLED";
            Thread.currentThread().interrupt();
            throw new CancellationException("生物学采集协调线程被中断");
        } catch (CancellationException error) {
            finalStatus = "CANCELLED";
            throw error;
        } finally {
            pending.keySet().forEach(future -> future.cancel(true));
            log.info("生物学采集结束 taskId={} target={} status={} elapsedMs={} thread={}",
                    requestId, identity.symbol(), finalStatus, elapsed(start), Thread.currentThread().getName());
        }
    }

    private void submit(String name, Supplier<SourceResult> call, String taskId, BooleanSupplier cancelled,
            CompletionService<SourceResult> completed, Map<Future<SourceResult>, String> pending, Map<String, SourceResult> results) {
        checkCancelled(cancelled);
        try { pending.put(completed.submit(() -> invoke(name, call, taskId, cancelled)), name); }
        catch (RejectedExecutionException error) {
            results.put(name, failed(name, "EXECUTOR_REJECTED", "采集线程池繁忙或已关闭，本来源未执行"));
            log.warn("生物学来源提交失败 taskId={} source={} reason=EXECUTOR_REJECTED", taskId, name);
        }
    }

    private SourceResult invoke(String name, Supplier<SourceResult> call, String taskId, BooleanSupplier cancelled) {
        long start = System.nanoTime();
        String status = "FAILED";
        log.info("生物学来源任务开始 taskId={} source={} thread={}", taskId, name, Thread.currentThread().getName());
        try {
            checkCancelled(cancelled);
            SourceResult result = Objects.requireNonNull(call.get(), "生物学客户端返回空结果");
            if (!name.equals(result.source())) throw new IllegalStateException("生物学客户端来源标识不一致");
            checkCancelled(cancelled);
            status = result.status().name();
            return result;
        } catch (CancellationException error) { status = "CANCELLED"; throw error;
        } finally {
            log.info("生物学来源任务结束 taskId={} source={} status={} elapsedMs={} thread={}",
                    taskId, name, status, elapsed(start), Thread.currentThread().getName());
        }
    }

    private SourceResult read(String name, Future<SourceResult> future, BooleanSupplier cancelled) throws InterruptedException {
        try { return future.get(); }
        catch (ExecutionException error) {
            checkCancelled(cancelled);
            if (error.getCause() instanceof CancellationException cancellation) throw cancellation;
            return failed(name, "CLIENT_EXECUTION_FAILED", "生物学来源执行异常（" + error.getCause().getClass().getSimpleName() + "），未自动重试");
        }
    }

    private List<String> candidates(SourceResult search) {
        // 失败/截断搜索的已取得PMID仍可补详情；保留官方候选顺序且不改动原记录。
        return search.records().stream().map(row -> row.path("pmid").asText()).distinct().toList();
    }

    private ObjectNode queryPlan(Identity identity) {
        LinkedHashMap<String, String> terms = new LinkedHashMap<>();
        terms.put(identity.symbol().toUpperCase(Locale.ROOT), identity.symbol());
        int invalid = 0, limited = 0, duplicates = 0;
        for (String alias : identity.aliases() == null ? List.<String>of() : identity.aliases()) {
            if (!geneTerm(alias)) { invalid++; continue; }
            String key = alias.toUpperCase(Locale.ROOT);
            if (terms.containsKey(key)) { duplicates++; continue; }
            if (terms.size() >= MAX_TERMS) { limited++; continue; }
            terms.put(key, alias);
        }
        StringJoiner query = new StringJoiner(" OR ", "(", ")");
        terms.values().forEach(term -> query.add("\"" + term + "\"[Title/Abstract]"));
        ObjectNode plan = json.createObjectNode().put("symbol", identity.symbol()).put("uniprotAccession", identity.uniprotAccession())
                .put("query", query.toString()).put("speciesScope", "notRestricted").put("maxPublications", maxPublications)
                .put("maxTerms", MAX_TERMS).put("invalidAliases", invalid).put("limitedAliases", limited).put("duplicateAliases", duplicates);
        var accepted = plan.putArray("acceptedTerms");
        terms.values().forEach(accepted::add);
        return plan;
    }

    private SourceResult withPlan(SourceResult source, ObjectNode plan) {
        ObjectNode metadata = source.metadata() instanceof ObjectNode object ? object.deepCopy() : json.createObjectNode();
        metadata.set("biologyQuery", plan.deepCopy());
        return new SourceResult(source.source(), source.status(), source.complete(), source.total(), source.records(), metadata,
                source.requests(), source.limitations());
    }

    private SourceResult failed(String name, String reason, String message) {
        return new SourceResult(name, SourceStatus.FAILED, false, -1, List.of(),
                json.createObjectNode().put("failureReason", reason), List.of(), List.of(message));
    }

    private static boolean geneTerm(String value) { return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"); }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("生物学采集已取消");
    }
}
