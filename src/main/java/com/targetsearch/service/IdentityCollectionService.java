package com.targetsearch.service;

import com.targetsearch.agents.IdentityAgent;
import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 第一步的身份核验、官方数据采集与结果封装；模型分析委托IdentityAgent。 */
@Service
public class IdentityCollectionService {
    private static final Logger log = LoggerFactory.getLogger(IdentityCollectionService.class);
    private static final List<String> SOURCES = List.of("ensembl", "interpro", "open-targets", "gwas", "omim", "clinvar");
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
        AtomicBoolean stopped = new AtomicBoolean();
        BooleanSupplier stop = () -> stopped.get() || cancelled.getAsBoolean();
        Set<Future<?>> sourceWork = ConcurrentHashMap.newKeySet();
        Set<CompletableFuture<SectionAnalysis>> modelWork = ConcurrentHashMap.newKeySet();
        Map<String, CompletableFuture<SourceResult>> pending = new LinkedHashMap<>();
        Map<String, CompletableFuture<SectionAnalysis>> sections = new LinkedHashMap<>();
        AtomicLong firstAnalysis = new AtomicLong(), lastAnalysis = new AtomicLong();
        Map<String, List<String>> dependencies = identityAgent.sectionDependencies();
        Analysis analysis;
        try {
            for (SourceResult shared : resolved.sources()) pending.put(shared.source(), CompletableFuture.completedFuture(shared));
            for (String name : SOURCES) pending.put(name, submitSource(name, requestId, stop, sourceWork,
                    () -> clients.collect(name, resolved.identity())));
            pending.put("open-targets-genetics", pending.get("open-targets").thenCompose(associations -> {
                checkCancelled(stop);
                return submitSource("open-targets-genetics", requestId, stop, sourceWork,
                        () -> clients.collectGeneticEvidence(resolved.identity(), associations));
            }));
            for (var dependency : dependencies.entrySet()) {
                String sectionId = dependency.getKey();
                List<CompletableFuture<SourceResult>> inputs = dependency.getValue().stream()
                        .map(name -> pending.getOrDefault(name, CompletableFuture.completedFuture(failed(name, "本小节依赖来源未提供")))).toList();
                sections.put(sectionId, CompletableFuture.allOf(inputs.toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
                    checkCancelled(stop);
                    // allOf已完成，此处只读取已完成快照，不在source/llm池等待采集。
                    List<SourceResult> snapshot = inputs.stream().map(CompletableFuture::join).toList();
                    log.info("身份小节依赖就绪 taskId={} section={} sources={} thread={}", requestId, sectionId, dependency.getValue(), Thread.currentThread().getName());
                    firstAnalysis.compareAndSet(0, System.nanoTime());
                    CompletableFuture<SectionAnalysis> model = identityAgent.analyzeSectionAsync(requestId, resolved.identity(), sectionId, snapshot, stop);
                    modelWork.add(model);
                    if (stop.getAsBoolean()) model.cancel(true);
                    return model.whenComplete((value, error) -> lastAnalysis.accumulateAndGet(System.nanoTime(), Math::max));
                }));
            }
            List<CompletableFuture<?>> allWork = new ArrayList<>(pending.values()); allWork.addAll(sections.values());
            CompletableFuture<Void> all = CompletableFuture.allOf(allWork.toArray(CompletableFuture[]::new));
            while (!all.isDone()) {
                checkCancelled(stop);
                if (executor.isShutdown()) {
                    pending.forEach((name, future) -> {
                        if (!future.isDone()) future.complete(failed(name, "采集线程池已关闭，本来源未完成"));
                    });
                    sourceWork.forEach(future -> future.cancel(true));
                }
                if (identityAgent.analysisExecutorShutdown()) {
                    sections.forEach((id, future) -> {
                        if (!future.isDone()) future.complete(identityAgent.unavailableSection(id, "模型线程池已关闭，本小节未完成"));
                    });
                    modelWork.forEach(future -> { if (!future.isDone()) future.cancel(true); });
                }
                try { all.get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException ignored) { }
                catch (ExecutionException error) { break; }
            }
            checkCancelled(stop);
            for (String name : SOURCES) sources.add(sourceResult(name, pending.get(name), stop));
            sources.add(sourceResult("open-targets-genetics", pending.get("open-targets-genetics"), stop));
            List<SectionAnalysis> completed = new ArrayList<>();
            for (var section : sections.entrySet()) {
                try { completed.add(section.getValue().join()); }
                catch (CompletionException | CancellationException error) {
                    checkCancelled(stop);
                    completed.add(identityAgent.unavailableSection(section.getKey(), "本小节依赖采集或分析未完成，已保留其他小节"));
                }
            }
            long analysisMs = firstAnalysis.get() == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, lastAnalysis.get() - firstAnalysis.get()));
            analysis = identityAgent.assemble(completed, analysisMs);
            checkCancelled(stop);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt(); throw new CancellationException("第一步协调等待被中断");
        } finally {
            stopped.set(true);
            sourceWork.forEach(future -> future.cancel(true));
            pending.values().forEach(future -> { if (!future.isDone()) future.cancel(true); });
            modelWork.forEach(future -> { if (!future.isDone()) future.cancel(true); });
            sections.values().forEach(future -> { if (!future.isDone()) future.cancel(true); });
        }
        boolean complete = sources.stream().allMatch(s -> s.complete()
                && (s.status() == SourceStatus.SUCCESS || s.status() == SourceStatus.NO_HITS));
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

    private CompletableFuture<SourceResult> submitSource(String name, String taskId, BooleanSupplier cancelled,
            Set<Future<?>> work, Supplier<SourceResult> call) {
        checkCancelled(cancelled);
        CompletableFuture<SourceResult> result = new CompletableFuture<>();
        FutureTask<SourceResult> task = new FutureTask<>(() -> {
            checkCancelled(cancelled);
            long start = System.nanoTime(); String status = "FAILED";
            log.info("身份来源采集开始 taskId={} source={} thread={}", taskId, name, Thread.currentThread().getName());
            try {
                SourceResult value = Objects.requireNonNull(call.get());
                if (!name.equals(value.source())) throw new IllegalStateException("来源标识不一致");
                checkCancelled(cancelled); status = value.status().name(); return value;
            } catch (CancellationException error) { status = "CANCELLED"; throw error;
            } catch (RuntimeException error) {
                checkCancelled(cancelled);
                log.warn("身份来源执行异常 taskId={} source={} errorType={}", taskId, name, error.getClass().getSimpleName());
                return failed(name, "来源执行异常，已保留其他来源；未自动重试");
            } finally {
                log.info("身份来源采集结束 taskId={} source={} status={} elapsedMs={} thread={}", taskId, name, status, elapsed(start), Thread.currentThread().getName());
            }
        }) {
            @Override protected void done() {
                work.remove(this);
                try { result.complete(get()); }
                catch (ExecutionException error) { result.completeExceptionally(error.getCause()); }
                catch (CancellationException error) { result.completeExceptionally(error); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); result.completeExceptionally(error); }
            }
        };
        work.add(task);
        try {
            checkCancelled(cancelled); executor.execute(task);
        } catch (RejectedExecutionException error) {
            result.complete(failed(name, "采集线程池繁忙或已关闭，本来源未执行")); task.cancel(false);
        } catch (RuntimeException error) { task.cancel(true); throw error; }
        if (cancelled.getAsBoolean()) task.cancel(true);
        return result;
    }

    private SourceResult sourceResult(String name, CompletableFuture<SourceResult> future, BooleanSupplier cancelled) {
        try { return future.join(); }
        catch (CompletionException | CancellationException error) {
            checkCancelled(cancelled); return failed(name, "来源任务被中断或未完成，已保留其他来源");
        }
    }

    private SourceResult failed(String name, String message) {
        return new SourceResult(name, SourceStatus.FAILED, false, -1, List.of(), JsonMapper.builder().build().createObjectNode(), List.of(), List.of(message));
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("调研已取消或结束，不再启动后续调用");
        }
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
