package com.targetsearch.service;

import com.targetsearch.client.PdbeClient;
import com.targetsearch.client.RcsbClient;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 第三步的结构采集：复用已核验身份，先查RCSB，再有界并行查询各条目的PDBe详情。
 * 同步协调入口应从workflowExecutor等上层线程调用，不能放到自身使用的sourceExecutor中等待。
 * 本服务不重新核验身份、不调用模型，也不更新任务状态。
 */
@Service
public class StructureService {
    private static final Logger log = LoggerFactory.getLogger(StructureService.class);
    private final RcsbClient rcsb;
    private final PdbeClient pdbe;
    private final ExecutorService executor;
    private final CollectionProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();

    public StructureService(RcsbClient rcsb, PdbeClient pdbe,
            @Qualifier("sourceExecutor") ExecutorService executor, CollectionProperties properties) {
        this.rcsb = rcsb;
        this.pdbe = pdbe;
        this.executor = executor;
        this.properties = properties;
    }

    /** identity必须来自身份核验；便捷入口自动生成本次采集编号。 */
    public CollectionResult collect(Identity identity) {
        return collect(identity, UUID.randomUUID().toString(), () -> false);
    }

    public CollectionResult collect(Identity identity, String requestId, BooleanSupplier cancelled) {
        Objects.requireNonNull(identity, "identity不能为空");
        return collectAfterIdentity(identity.symbol(), requestId,
                new TargetIdentityResolver.Resolved(identity, List.of(), ""), cancelled);
    }

    /** 与第一步共用Resolved，保留HGNC/UniProt的原始记录和审计，不再次查询身份来源。 */
    public CollectionResult collectAfterIdentity(String target, String requestId,
            TargetIdentityResolver.Resolved resolved, BooleanSupplier cancelled) {
        Objects.requireNonNull(target, "target不能为空");
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(resolved, "resolved不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        long start = System.nanoTime();
        List<SourceResult> sources = new ArrayList<>(resolved.sources());
        Identity identity = resolved.identity();
        if (identity == null) {
            return new CollectionResult(requestId, target, "IDENTITY_UNRESOLVED", null, elapsed(start),
                    resolved.error(), List.copyOf(sources), List.of("身份核验未通过，未执行结构查询。"), null);
        }
        if (identity.taxonId() != 9606 || !identity.reviewed()
                || identity.uniprotAccession() == null || identity.uniprotAccession().isBlank()) {
            throw new IllegalArgumentException("结构采集需要已核验的人类reviewed UniProt身份");
        }
        int parallelism = properties.getStructureParallelism();
        if (parallelism < 1 || parallelism > 32) throw new IllegalArgumentException("structure-parallelism必须在1至32之间");
        log.info("结构采集开始 taskId={} target={} thread={}", requestId, identity.symbol(), Thread.currentThread().getName());
        try {
            SourceResult search = search(identity, requestId, cancelled);
            sources.add(search);
            if (!search.records().isEmpty()) {
                List<SourceResult> details = collectDetails(search, parallelism, requestId, cancelled);
                sources.add(mergeDetails(search, details));
            }
            checkCancelled(cancelled);
            boolean complete = sources.stream().allMatch(s -> s.complete()
                    && (s.status() == SourceStatus.SUCCESS || s.status() == SourceStatus.NO_HITS));
            String status = complete ? "COLLECTED" : "PARTIAL";
            log.info("结构采集结束 taskId={} target={} status={} entries={} elapsedMs={}",
                    requestId, identity.symbol(), status, search.records().size(), elapsed(start));
            return new CollectionResult(requestId, identity.symbol(), status, identity, elapsed(start),
                    complete ? "结构数据采集已完成；尚未执行模型分析" : "结构数据采集存在缺口，已保留成功数据及请求审计",
                    List.copyOf(sources), List.of(
                    "结构清单仅覆盖本次UniProt交叉引用检索到的实验条目，不包括预测模型。",
                    "结构命中不等于全长、野生型、特定配体状态或可药性证据；当前仅采集原始数据，未调用模型。",
                    "PDBe摘要未返回不能否定RCSB条目存在；配体、分辨率或DOI缺失均保留为缺失或采集缺口。"), null);
        } catch (CancellationException error) {
            log.info("结构采集取消 taskId={} target={} elapsedMs={}", requestId, identity.symbol(), elapsed(start));
            throw error;
        }
    }

    private SourceResult search(Identity identity, String requestId, BooleanSupplier cancelled) {
        Future<SourceResult> future;
        try {
            future = executor.submit(() -> invoke("rcsb", identity.uniprotAccession(), requestId, cancelled,
                    () -> rcsb.collect(identity.uniprotAccession(), cancelled)));
        } catch (RejectedExecutionException error) {
            return failed("rcsb", "采集线程池繁忙或已关闭，RCSB查询未执行");
        }
        try {
            while (true) {
                checkCancelled(cancelled);
                if (executor.isShutdown() && !future.isDone()) return failed("rcsb", "采集线程池已关闭，RCSB查询未完成");
                try { return future.get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException ignored) { /* 定期检查逻辑取消与线程池关闭。 */ }
                catch (ExecutionException error) { return failureOf("rcsb", error); }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException("结构采集协调线程被中断");
        } finally {
            if (!future.isDone()) future.cancel(true);
        }
    }

    /** 滑动窗口只保留parallelism个在途任务，不把整个PDB清单一次性塞进共享队列。 */
    private List<SourceResult> collectDetails(SourceResult search, int parallelism, String requestId,
            BooleanSupplier cancelled) {
        int count = search.records().size(), next = 0;
        SourceResult[] results = new SourceResult[count];
        CompletionService<SourceResult> completed = new ExecutorCompletionService<>(executor);
        Map<Future<SourceResult>, Integer> pending = new HashMap<>();
        try {
            while (next < count || !pending.isEmpty()) {
                checkCancelled(cancelled);
                if (executor.isShutdown()) {
                    for (var entry : pending.entrySet()) {
                        results[entry.getValue()] = entry.getKey().isDone() ? readDetail(entry.getKey())
                                : failed("pdbe", "采集线程池已关闭，详情查询未完成");
                    }
                    while (next < count) results[next++] = failed("pdbe", "采集线程池已关闭，详情查询未执行");
                    break;
                }
                while (next < count && pending.size() < parallelism) {
                    checkCancelled(cancelled);
                    int index = next++;
                    String id = search.records().get(index).path("identifier").asText();
                    try {
                        Future<SourceResult> future = completed.submit(() ->
                                invoke("pdbe", id, requestId, cancelled, () -> pdbe.collect(id, cancelled)));
                        pending.put(future, index);
                    } catch (RejectedExecutionException error) {
                        results[index] = failed("pdbe", "采集线程池繁忙或已关闭，本条目详情未执行");
                    }
                }
                if (pending.isEmpty()) continue;
                Future<SourceResult> future = completed.poll(100, TimeUnit.MILLISECONDS);
                if (future == null) continue;
                int index = pending.remove(future);
                results[index] = readDetail(future);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException("结构采集协调线程被中断");
        } finally {
            pending.keySet().forEach(future -> future.cancel(true));
        }
        checkCancelled(cancelled);
        // 写回RCSB原顺序，完成先后不影响记录编号与审计索引。
        return List.of(results);
    }

    private SourceResult readDetail(Future<SourceResult> future) throws InterruptedException {
        try { return future.get(); }
        catch (ExecutionException error) { return failureOf("pdbe", error); }
    }

    private SourceResult invoke(String source, String id, String requestId, BooleanSupplier cancelled,
            Supplier<SourceResult> call) {
        checkCancelled(cancelled);
        long start = System.nanoTime();
        log.info("结构来源任务开始 taskId={} source={} entry={} thread={}", requestId, source, id, Thread.currentThread().getName());
        SourceResult result = null;
        try {
            result = Objects.requireNonNull(call.get(), "结构客户端返回空结果");
            checkCancelled(cancelled);
            return result;
        } finally {
            log.info("结构来源任务结束 taskId={} source={} entry={} status={} elapsedMs={}",
                    requestId, source, id, result == null ? "INTERRUPTED_OR_FAILED" : result.status(), elapsed(start));
        }
    }

    /** 合并为唯一pdbe来源；各条目的完整状态与原始metadata独立保留，审计索引改为合并后的1-based索引。 */
    private SourceResult mergeDetails(SourceResult search, List<SourceResult> details) {
        var records = new ArrayList<tools.jackson.databind.JsonNode>();
        var requests = new ArrayList<RequestAudit>();
        var limitations = new LinkedHashSet<String>();
        ObjectNode metadata = json.createObjectNode().put("recordUnit", "PDB entry")
                .put("requestedEntries", details.size()).put("searchComplete", search.complete())
                .put("searchStatus", search.status().name());
        var entries = metadata.putArray("entries");
        boolean complete = search.complete() && search.status() == SourceStatus.SUCCESS;
        if (!complete) limitations.add("RCSB清单未完整获取，详情仅覆盖已取得的条目，不能视为全量结构结果。");
        for (int i = 0; i < details.size(); i++) {
            SourceResult detail = details.get(i);
            String id = search.records().get(i).path("identifier").asText();
            ObjectNode entry = entries.addObject().put("rcsbIdentifier", id).put("status", detail.status().name())
                    .put("complete", detail.complete()).put("total", detail.total()).put("recordCount", detail.records().size())
                    .put("requestCount", detail.requests().size());
            if (!detail.records().isEmpty()) entry.put("recordStartIndex", records.size() + 1);
            if (!detail.requests().isEmpty()) entry.put("requestStartIndex", requests.size() + 1);
            var entryMetadata = detail.metadata().deepCopy();
            for (var dataset : entryMetadata.path("datasets")) {
                if (dataset instanceof ObjectNode state && state.path("requestIndex").isIntegralNumber()) {
                    state.put("requestIndex", state.path("requestIndex").asInt() + requests.size());
                }
            }
            entry.set("metadata", entryMetadata);
            entry.set("limitations", json.valueToTree(detail.limitations()));
            records.addAll(detail.records());
            requests.addAll(detail.requests());
            detail.limitations().forEach(reason -> limitations.add(id + "：" + reason));
            if (detail.status() != SourceStatus.SUCCESS || !detail.complete() || detail.records().size() != 1) {
                complete = false;
                limitations.add(id + "：已被RCSB检索到，但PDBe详情未完整返回，保留为采集缺口。");
            }
        }
        metadata.put("recordedEntries", records.size());
        return new SourceResult("pdbe", complete ? SourceStatus.SUCCESS : SourceStatus.FAILED, complete,
                search.total(), List.copyOf(records), metadata, List.copyOf(requests), List.copyOf(limitations));
    }

    private SourceResult failureOf(String source, ExecutionException error) {
        if (error.getCause() instanceof CancellationException cancelled) throw cancelled;
        return failed(source, "结构来源执行异常（" + error.getCause().getClass().getSimpleName() + "），未自动重试");
    }

    private SourceResult failed(String source, String reason) {
        return new SourceResult(source, SourceStatus.FAILED, false, -1, List.of(),
                json.createObjectNode(), List.of(), List.of(reason));
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("结构采集已取消");
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
