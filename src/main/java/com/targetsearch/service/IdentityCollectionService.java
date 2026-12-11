package com.targetsearch.service;

import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.core.io.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

@Service
public class IdentityCollectionService {
    private static final Logger log = LoggerFactory.getLogger(IdentityCollectionService.class);
    private static final Pattern REFERENCE = Pattern.compile("\\[([A-Za-z][A-Za-z0-9-]*:[A-Za-z0-9_-]+)\\]");
    private final TargetIdentityResolver resolver;
    private final IdentitySourceClients clients;
    private final ExecutorService executor;
    private final ChatClient chatClient;
    private final String analysisUserPrompt;
    private final String chapterFramework;
    private final String model;
    private final String chapterFooter;
    private final IdentityEvidenceService evidenceService;
    private record Section(String id, List<String> sources) {}
    private static final List<Section> SECTIONS = List.of(
            new Section("1.1", List.of("hgnc", "uniprot", "ensembl", "interpro")),
            new Section("1.2", List.of("open-targets")),
            new Section("1.3", List.of("gwas", "omim", "clinvar")));

    public IdentityCollectionService(TargetIdentityResolver resolver, IdentitySourceClients clients,
            @Qualifier("collectionExecutor") ExecutorService executor, ChatClient.Builder builder,
            @Value("classpath:prompts/first_targetIndentity/analysis-system.txt") Resource system,
            @Value("classpath:prompts/first_targetIndentity/analysis-user.txt") Resource user,
            @Value("classpath:prompts/first_targetIndentity/chapter-framework.txt") Resource framework,
            @Value("classpath:prompts/first_targetIndentity/chapter-footer.txt") Resource footer,
            @Value("${spring.ai.deepseek.chat.model}") String model, IdentityEvidenceService evidenceService) throws IOException {
        this.resolver = resolver;
        this.clients = clients;
        this.executor = executor;
        this.chatClient = builder.defaultSystem(system.getContentAsString(StandardCharsets.UTF_8)).build();
        this.analysisUserPrompt = user.getContentAsString(StandardCharsets.UTF_8);
        this.chapterFramework = framework.getContentAsString(StandardCharsets.UTF_8);
        this.model = model;
        this.evidenceService = evidenceService;
        this.chapterFooter = footer.getContentAsString(StandardCharsets.UTF_8).strip();
        for (Section section : SECTIONS) sectionTitle(section);
    }

    public CollectionResult collect(String target) {
        long start = System.nanoTime();
        String requestId = UUID.randomUUID().toString();
        TargetIdentityResolver.Resolved resolved = resolver.resolve(target);
        List<SourceResult> sources = new ArrayList<>(resolved.sources());
        if (resolved.identity() == null) {
            return new CollectionResult(requestId, target, "IDENTITY_UNRESOLVED", null, elapsed(start),
                    resolved.error(), sources, List.of("身份核验未通过，未执行后续来源采集；未调用模型。"), null);
        }
        List<CompletableFuture<SourceResult>> futures = new ArrayList<>();
        for (String name : List.of("ensembl", "interpro", "open-targets", "gwas", "omim", "clinvar")) {
            try { futures.add(CompletableFuture.supplyAsync(() -> clients.collect(name, resolved.identity()), executor)); }
            catch (RejectedExecutionException e) {
                futures.add(CompletableFuture.completedFuture(new SourceResult(name, SourceStatus.FAILED, false, -1,
                        List.of(), JsonMapper.builder().build().createObjectNode(), List.of(), List.of("采集线程池繁忙，本来源未执行"))));
            }
        }
        for (CompletableFuture<SourceResult> future : futures) sources.add(future.join());
        boolean complete = sources.stream().allMatch(s -> s.complete()
                && (s.status() == SourceStatus.SUCCESS || s.status() == SourceStatus.NO_HITS));
        // 先等全部来源返回，再分别生成三个小节；只分析，不向模型提供工具。
        Analysis analysis = analyze(requestId, resolved.identity(), sources);
        boolean analyzed = "COMPLETED".equals(analysis.status());
        return new CollectionResult(requestId, resolved.identity().symbol(), complete ? "COLLECTED" : "PARTIAL",
                resolved.identity(), elapsed(start), !analyzed ? "采集已结束，模型分析失败；已保留采集结果"
                        : complete ? "身份核验、官方API采集与模型分析已完成" : "模型分析已完成，部分来源未完整采集，请结合缺口阅读",
                sources, List.of("模型仅依据本次提供的证据分析；回答为AI初稿，关键结论需人工核验。",
                "采集完整性不代表科学证据强弱；无命中、请求失败和证据不足分别处理。",
                "模型输入采用字段精简、全部已采集记录统计及分层代表记录；全量统计不代表模型逐条阅读原始记录。inputCoverage披露实际覆盖。",
                "当前结果随响应返回，未写入Redis。需要保留时请下载采集JSON。"), analysis);
    }

    private Analysis analyze(String requestId, Identity identity, List<SourceResult> sources) {
        long start = System.nanoTime();
        List<CompletableFuture<SectionAnalysis>> futures = new ArrayList<>();
        for (Section section : SECTIONS) {
            try {
                futures.add(CompletableFuture.supplyAsync(() -> analyzeSection(requestId, identity,
                        sources.stream().filter(s -> section.sources().contains(s.source())).toList(), section), executor));
            } catch (RejectedExecutionException e) {
                futures.add(CompletableFuture.completedFuture(new SectionAnalysis(section.id(), sectionTitle(section),
                        "FAILED", "", 0, "分析线程池繁忙，本小节未执行", List.of())));
            }
        }
        List<SectionAnalysis> sections = futures.stream().map(CompletableFuture::join).toList();
        List<InputCoverage> coverage = sections.stream().flatMap(section -> section.inputCoverage().stream()).toList();
        boolean completed = sections.stream().allMatch(section -> "COMPLETED".equals(section.status()));
        String status = completed ? "COMPLETED" : sections.stream().anyMatch(section -> "TIMED_OUT".equals(section.status())) ? "TIMED_OUT" : "FAILED";
        String answer = sections.stream().filter(section -> "COMPLETED".equals(section.status()))
                .map(section -> section.title() + "\n" + section.answer()).collect(java.util.stream.Collectors.joining("\n\n"));
        if (!answer.isBlank()) answer = chapterFramework.lines().findFirst().orElseThrow() + "\n\n" + answer + "\n\n" + chapterFooter;
        return new Analysis(status, answer, elapsed(start), completed ? "DeepSeek已分别生成三个小节，程序已按框架组装第一章"
                : "部分小节生成失败或超时；成功小节及采集数据已保留，请查看sections中的具体说明。未自动重试。", coverage, sections);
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
                            .param("sectionId", section.id()).param("evidence", evidence.context()))
                    .call().chatResponse();
            if (response == null || response.getResult() == null) throw new AnswerValidationException("模型未返回回答");
            if (response.getResult().getMetadata().getFinishReasonCategory() != FinishReasonCategory.COMPLETED)
                throw new AnswerValidationException("模型未正常结束或输出被截断（" + response.getResult().getMetadata().getFinishReasonCategory() + "）");
            String answer = response.getResult().getOutput().getText();
            if (answer == null || answer.isBlank()) throw new AnswerValidationException("模型回答为空");
            var matches = REFERENCE.matcher(answer);
            boolean cited = false;
            while (matches.find()) {
                if (!evidence.references().contains(matches.group(1))) {
                    String invalid = matches.group(1);
                    throw new AnswerValidationException("模型引用了未提供的证据编号：" + invalid.substring(0, Math.min(64, invalid.length())));
                }
                cited = true;
            }
            if (!cited) throw new AnswerValidationException("模型未关联本次证据编号");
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

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}
