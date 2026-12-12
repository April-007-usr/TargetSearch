package com.targetsearch.agents;

import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.service.IdentityEvidenceService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 第一步的模型分析流：准备分节证据、并行调用模型、校验引用并组装正文。
 * 输入由采集服务提供，不在此查询官方数据源；模型不接收工具，也不自动重试。
 */
@Component
public class IdentityAgent {
    private static final Logger log = LoggerFactory.getLogger(IdentityAgent.class);
    private static final String EVIDENCE_ID = "[A-Za-z][A-Za-z0-9-]*\\s*[:：]\\s*[A-Za-z0-9_-]+";
    private static final Pattern REFERENCE_GROUP = Pattern.compile(
            "[\\[［【]\\s*(" + EVIDENCE_ID + "(?:\\s*[,，;；、]\\s*" + EVIDENCE_ID + ")*)\\s*[\\]］】]");
    private static final Pattern NUMERIC_REFERENCE = Pattern.compile("[\\[［【]\\s*\\d+(?:\\s*[,，;；、-]\\s*\\d+)*\\s*[\\]］】]");
    private final ExecutorService llmExecutor;
    private final ChatClient chatClient;
    private final String analysisUserPrompt;
    private final String chapterFramework;
    private final String model;
    private final String chapterFooter;
    private final IdentityEvidenceService evidenceService;
    private record Section(String id, List<String> sources) {}
    private static final List<Section> SECTIONS = List.of(
            new Section("1.1", List.of("hgnc", "uniprot", "ensembl", "interpro")),
            new Section("1.2", List.of("open-targets", "open-targets-genetics")),
            new Section("1.3", List.of("gwas", "omim", "clinvar")));

    public IdentityAgent(
            @Qualifier("llmExecutor") ExecutorService llmExecutor, ChatClient.Builder builder,
            @Value("classpath:prompts/first_targetIndentity/analysis-system.txt") Resource system,
            @Value("classpath:prompts/first_targetIndentity/analysis-user.txt") Resource user,
            @Value("classpath:prompts/first_targetIndentity/chapter-framework.txt") Resource framework,
            @Value("classpath:prompts/first_targetIndentity/chapter-footer.txt") Resource footer,
            @Value("${spring.ai.deepseek.chat.model}") String model, IdentityEvidenceService evidenceService) throws IOException {
        this.llmExecutor = llmExecutor;
        this.chatClient = builder.defaultSystem(system.getContentAsString(StandardCharsets.UTF_8)).build();
        this.analysisUserPrompt = user.getContentAsString(StandardCharsets.UTF_8);
        this.chapterFramework = framework.getContentAsString(StandardCharsets.UTF_8);
        this.model = model;
        this.evidenceService = evidenceService;
        this.chapterFooter = footer.getContentAsString(StandardCharsets.UTF_8).strip();
        for (Section section : SECTIONS) sectionTitle(section);
    }

    /** 分析已保存的证据快照，不重复采集。 */
    public Analysis analyze(String requestId, Identity identity, List<SourceResult> sources) {
        return analyze(requestId, identity, sources, () -> false);
    }

    /** 支持工作流在小节提交和执行边界检查逻辑取消。 */
    public Analysis analyze(String requestId, Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
        Objects.requireNonNull(requestId, "requestId不能为空");
        Objects.requireNonNull(identity, "identity不能为空");
        Objects.requireNonNull(sources, "sources不能为空");
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        long start = System.nanoTime();
        List<CompletableFuture<SectionAnalysis>> futures = new ArrayList<>();
        try {
            for (Section section : SECTIONS) {
                checkCancelled(cancelled);
                futures.add(analyzeSectionAsync(requestId, identity, section.id(), sources, cancelled));
            }
            CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
            while (!all.isDone()) {
                checkCancelled(cancelled);
                if (analysisExecutorShutdown()) {
                    for (int i = 0; i < futures.size(); i++) if (!futures.get(i).isDone()) {
                        futures.get(i).cancel(true);
                        futures.set(i, CompletableFuture.completedFuture(unavailableSection(SECTIONS.get(i).id(), "模型线程池已关闭，本小节未完成")));
                    }
                    break;
                }
                try { all.get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException ignored) { }
                catch (ExecutionException error) { throw new IllegalStateException("身份分析任务执行异常"); }
            }
            checkCancelled(cancelled);
            return assemble(futures.stream().map(CompletableFuture::join).toList(), elapsed(start));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt(); throw new CancellationException("身份分析等待被中断");
        } finally {
            futures.forEach(future -> { if (!future.isDone()) future.cancel(true); });
        }
    }

    /** 唯一的小节依赖目录；采集服务只在对应快照就绪后调用analyzeSectionAsync。 */
    public Map<String, List<String>> sectionDependencies() {
        Map<String, List<String>> result = new LinkedHashMap<>();
        SECTIONS.forEach(section -> result.put(section.id(), section.sources()));
        return Collections.unmodifiableMap(result);
    }

    public boolean analysisExecutorShutdown() { return llmExecutor.isShutdown(); }

    /** 此方法仅提交任务，不等待数据或模型；取消返回Future会中断实际模型工作。 */
    public CompletableFuture<SectionAnalysis> analyzeSectionAsync(String requestId, Identity identity, String sectionId,
            List<SourceResult> sources, BooleanSupplier cancelled) {
        Objects.requireNonNull(requestId); Objects.requireNonNull(identity); Objects.requireNonNull(cancelled);
        Section section = requireSection(sectionId);
        List<SourceResult> snapshot = sources.stream().filter(source -> section.sources().contains(source.source())).toList();
        checkCancelled(cancelled);
        CompletableFuture<SectionAnalysis> result = new CompletableFuture<>();
        long queuedAt = System.nanoTime();
        FutureTask<SectionAnalysis> task = new FutureTask<>(() -> {
            checkCancelled(cancelled);
            log.info("身份小节开始分析 requestId={} section={} thread={} queueWaitMs={}", requestId, sectionId, Thread.currentThread().getName(), elapsed(queuedAt));
            try {
                SectionAnalysis analysis = analyzeSection(requestId, identity, snapshot, section);
                checkCancelled(cancelled);
                return analysis;
            } catch (CancellationException error) {
                log.info("身份小节分析取消 requestId={} section={} thread={}", requestId, sectionId, Thread.currentThread().getName()); throw error;
            } catch (RuntimeException error) {
                checkCancelled(cancelled);
                log.warn("身份小节执行异常 requestId={} section={} errorType={}", requestId, sectionId, error.getClass().getSimpleName());
                return unavailableSection(sectionId, "本小节证据准备或分析异常，已保留其他小节");
            }
        }) {
            @Override protected void done() {
                try { result.complete(get()); }
                catch (ExecutionException error) { result.completeExceptionally(error.getCause()); }
                catch (CancellationException error) { result.completeExceptionally(error); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); result.completeExceptionally(error); }
            }
        };
        result.whenComplete((value, error) -> { if (result.isCancelled()) task.cancel(true); });
        try { llmExecutor.execute(task); }
        catch (RejectedExecutionException error) {
            result.complete(unavailableSection(sectionId, "分析线程池繁忙或已关闭，本小节未执行")); task.cancel(false);
        }
        return result;
    }

    public SectionAnalysis unavailableSection(String id, String message) {
        return new SectionAnalysis(id, sectionTitle(requireSection(id)), "FAILED", "", 0, message, List.of());
    }

    public Analysis assemble(List<SectionAnalysis> completedSections, long elapsedMs) {
        Map<String, SectionAnalysis> byId = new HashMap<>();
        for (SectionAnalysis section : completedSections) {
            requireSection(section.id());
            if (byId.putIfAbsent(section.id(), section) != null) throw new IllegalArgumentException("身份分析小节编号重复");
        }
        if (byId.size() != SECTIONS.size()) throw new IllegalArgumentException("身份分析缺少小节结果");
        List<SectionAnalysis> sections = SECTIONS.stream().map(section -> byId.get(section.id())).toList();
        List<InputCoverage> coverage = sections.stream().flatMap(section -> section.inputCoverage().stream()).toList();
        boolean completed = sections.stream().allMatch(section -> "COMPLETED".equals(section.status()));
        String status = completed ? "COMPLETED" : sections.stream().anyMatch(section -> "TIMED_OUT".equals(section.status())) ? "TIMED_OUT" : "FAILED";
        String answer = sections.stream().filter(section -> "COMPLETED".equals(section.status()))
                .map(section -> section.title() + "\n" + section.answer()).collect(java.util.stream.Collectors.joining("\n\n"));
        if (!answer.isBlank()) answer = chapterFramework.lines().findFirst().orElseThrow() + "\n\n" + answer + "\n\n" + chapterFooter;
        return new Analysis(status, answer, elapsedMs, completed ? "DeepSeek已分别生成三个小节，程序已按框架组装第一章"
                : "部分小节生成失败或超时；成功小节及采集数据已保留，请查看sections中的具体说明。未自动重试。", coverage, sections, evidenceService.interpretationGuide());
    }

    private Section requireSection(String id) {
        return SECTIONS.stream().filter(section -> section.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知身份分析小节"));
    }

    private String sectionTitle(Section section) {
        return chapterFramework.lines().map(String::strip).filter(line -> line.startsWith(section.id() + " "))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("章节框架缺少小节：" + section.id()));
    }

    private SectionAnalysis analyzeSection(String requestId, Identity identity, List<SourceResult> sources, Section section) {
        long start = System.nanoTime();
        IdentityEvidenceService.Prepared evidence = evidenceService.prepare(identity, sources, section.id());
        try {
            var response = chatClient.prompt()
                    .options(DeepSeekChatOptions.builder().model(model).maxTokens(2000).disableThinking())
                    .user(spec -> spec.text(analysisUserPrompt).param("target", identity.symbol())
                            .param("chapterFramework", chapterFramework).param("sectionTitle", sectionTitle(section))
                            .param("sectionId", section.id()).param("evidence", evidence.context())
                            .param("allowedEvidenceIds", String.join("、", new TreeSet<>(evidence.references()))))
                    .call().chatResponse();
            if (response == null || response.getResult() == null) throw new AnswerValidationException("模型未返回回答");
            if (response.getResult().getMetadata().getFinishReasonCategory() != FinishReasonCategory.COMPLETED)
                throw new AnswerValidationException("模型未正常结束或输出被截断（" + response.getResult().getMetadata().getFinishReasonCategory() + "）");
            String answer = response.getResult().getOutput().getText();
            if (answer == null || answer.isBlank()) throw new AnswerValidationException("模型回答为空");
            answer = normalizeReferences(answer, evidence.references());
            log.info("身份小节分析完成 requestId={} section={} elapsedMs={}", requestId, section.id(), elapsed(start));
            return new SectionAnalysis(section.id(), sectionTitle(section), "COMPLETED", answer.strip(), elapsed(start),
                    "本小节分析完成", evidence.coverage());
        } catch (RuntimeException e) {
            boolean timeout = false;
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException
                        || cause instanceof io.netty.handler.timeout.TimeoutException) timeout = true;
            }
            log.warn("身份小节分析失败 requestId={} section={} errorType={} validationReason={}", requestId, section.id(), e.getClass().getSimpleName(),
                    e instanceof AnswerValidationException ? e.getMessage() : "非回答校验错误");
            return new SectionAnalysis(section.id(), sectionTitle(section), timeout ? "TIMED_OUT" : "FAILED", "", elapsed(start), timeout
                    ? "DeepSeek分析超时，已保留采集结果；未自动重试。"
                    : e instanceof AnswerValidationException ? e.getMessage() + "，已保留采集结果；未自动重试。"
                    : "DeepSeek调用失败，已保留采集结果；请检查模型配置、额度或网络。未自动重试。", evidence.coverage());
        }
    }

    private static class AnswerValidationException extends RuntimeException {
        private AnswerValidationException(String reason) { super(reason); }
    }

    /** 只规范明确的证据ID排版，不推测纯数字引用或缺失引用的来源。 */
    private static String normalizeReferences(String answer, Set<String> allowed) {
        if (NUMERIC_REFERENCE.matcher(answer).find()) {
            throw new AnswerValidationException("模型使用了无法映射的数字引用（如[1]）；应输出本次证据ID，数字编号由前端生成");
        }
        var groups = REFERENCE_GROUP.matcher(answer);
        StringBuilder normalized = new StringBuilder();
        boolean cited = false;
        while (groups.find()) {
            StringBuilder replacement = new StringBuilder();
            for (String item : groups.group(1).split("\\s*[,，;；、]\\s*")) {
                String id = item.replaceAll("\\s+", "").replace('：', ':');
                if (!allowed.contains(id)) {
                    throw new AnswerValidationException("模型引用了未提供的证据编号：" + id.substring(0, Math.min(64, id.length())));
                }
                if (!"methods:interpretation".equals(id)) cited = true;
                replacement.append('[').append(id).append(']');
            }
            groups.appendReplacement(normalized, java.util.regex.Matcher.quoteReplacement(replacement.toString()));
        }
        groups.appendTail(normalized);
        if (!cited) throw new AnswerValidationException("模型未关联本次靶点证据ID；事实段落需使用本节白名单中的引用，不能仅引用方法定义");
        return normalized.toString();
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("调研已取消或结束，不再启动后续调用");
        }
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
