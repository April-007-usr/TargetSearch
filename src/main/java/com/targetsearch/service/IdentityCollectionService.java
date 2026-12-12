package com.targetsearch.service;

import com.targetsearch.agents.IdentityAgent;
import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** 第一步的身份核验、官方数据采集与结果封装；模型分析委托IdentityAgent。 */
@Service
public class IdentityCollectionService {
    private final TargetIdentityResolver resolver;
    private final IdentitySourceClients clients;
    private final ExecutorService executor;
    private final IdentityAgent identityAgent;

    public IdentityCollectionService(TargetIdentityResolver resolver, IdentitySourceClients clients,
            @Qualifier("collectionExecutor") ExecutorService executor, IdentityAgent identityAgent) {
        this.resolver = resolver;
        this.clients = clients;
        this.executor = executor;
        this.identityAgent = identityAgent;
    }

    public CollectionResult collect(String target) {
        return collect(target, UUID.randomUUID().toString(), () -> false);
    }

    /**
     * 后台任务入口，复用taskId。仅在阶段及子调用边界检查逻辑取消，
     * 不保证终止已经在途的HTTP请求或某个来源内部的分页循环。
     */
    public CollectionResult collect(String target, String requestId, BooleanSupplier cancelled) {
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        long start = System.nanoTime();
        TargetIdentityResolver.Resolved resolved = resolveIdentity(target, cancelled);
        return collectAfterIdentity(target, requestId, resolved, cancelled, start);
    }

    /**
     * 共享身份核验入口，只查询HGNC及UniProt，不采集其余来源，不调用模型。
     * 调用方应检查identity是否非空，再用同一份结果启动各独立业务分支。
     * sources同时携带身份原始记录与审计，不应只传递accession而丢掉核验依据。
     */
    public TargetIdentityResolver.Resolved resolveIdentity(String target, BooleanSupplier cancelled) {
        Objects.requireNonNull(target, "target不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        TargetIdentityResolver.Resolved resolved = resolver.resolve(target);
        checkCancelled(cancelled);
        return resolved;
    }

    /**
     * 继续执行第一步，复用已获取的身份及身份来源，不再次查询HGNC和UniProt。
     * 失败身份直接返回诊断结果，不访问后续来源或模型。
     * 此入口的elapsedMs只统计继续执行部分；完整入口collect仍包含身份核验耗时。
     */
    public CollectionResult collectAfterIdentity(String target, String requestId,
            TargetIdentityResolver.Resolved resolved, BooleanSupplier cancelled) {
        return collectAfterIdentity(target, requestId, resolved, cancelled, System.nanoTime());
    }

    private CollectionResult collectAfterIdentity(String target, String requestId,
            TargetIdentityResolver.Resolved resolved, BooleanSupplier cancelled, long start) {
        Objects.requireNonNull(target, "target不能为空");
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(resolved, "resolved不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        List<SourceResult> sources = new ArrayList<>(resolved.sources());
        if (resolved.identity() == null) {
            return new CollectionResult(requestId, target, "IDENTITY_UNRESOLVED", null, elapsed(start),
                    resolved.error(), sources, List.of("身份核验未通过，未执行后续来源采集；未调用模型。"), null);
        }
        List<CompletableFuture<SourceResult>> futures = new ArrayList<>();
        Map<String, CompletableFuture<SourceResult>> pending = new HashMap<>();
        for (String name : List.of("ensembl", "interpro", "open-targets", "gwas", "omim", "clinvar")) {
            checkCancelled(cancelled);
            try { futures.add(CompletableFuture.supplyAsync(() -> {
                checkCancelled(cancelled);
                return clients.collect(name, resolved.identity());
            }, executor)); }
            catch (RejectedExecutionException e) {
                futures.add(CompletableFuture.completedFuture(new SourceResult(name, SourceStatus.FAILED, false, -1,
                        List.of(), JsonMapper.builder().build().createObjectNode(), List.of(), List.of("采集线程池繁忙，本来源未执行"))));
            }
            pending.put(name, futures.get(futures.size() - 1));
        }
        futures.add(pending.get("open-targets").thenApplyAsync(associations -> {
                    checkCancelled(cancelled);
                    return clients.collectGeneticEvidence(resolved.identity(), associations);
                }, executor)
                .exceptionally(e -> new SourceResult("open-targets-genetics", SourceStatus.FAILED, false, -1,
                        List.of(), JsonMapper.builder().build().createObjectNode(), List.of(), List.of("具体遗传证据采集未能执行；关联汇总仍保留"))));
        for (CompletableFuture<SourceResult> future : futures) sources.add(future.join());
        checkCancelled(cancelled);
        boolean complete = sources.stream().allMatch(s -> s.complete()
                && (s.status() == SourceStatus.SUCCESS || s.status() == SourceStatus.NO_HITS));
        // 先等全部来源返回，再分别生成三个小节；只分析，不向模型提供工具。
        Analysis analysis = identityAgent.analyze(requestId, resolved.identity(), sources, cancelled);
        checkCancelled(cancelled);
        boolean analyzed = "COMPLETED".equals(analysis.status());
        return new CollectionResult(requestId, resolved.identity().symbol(), complete ? "COLLECTED" : "PARTIAL",
                resolved.identity(), elapsed(start), !analyzed ? "采集已结束，模型分析失败；已保留采集结果"
                        : complete ? "身份核验、官方API采集与模型分析已完成" : "模型分析已完成，部分来源未完整采集，请结合缺口阅读",
                sources, List.of("模型仅依据本次提供的证据分析；回答为AI初稿，关键结论需人工核验。",
                "采集完整性不代表科学证据强弱；无命中、请求失败和证据不足分别处理。",
                "模型输入采用字段精简、全部已采集记录统计及分层代表记录；全量统计不代表模型逐条阅读原始记录。inputCoverage披露实际覆盖。",
                "采集JSON保留原始记录与查询审计，可下载用于后续核验。"), analysis);
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("调研已取消或结束，不再启动后续调用");
        }
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
