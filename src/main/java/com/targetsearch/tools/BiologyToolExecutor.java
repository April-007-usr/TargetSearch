package com.targetsearch.tools;

import com.targetsearch.client.PubMedClient;
import com.targetsearch.client.StepSearchClient;
import com.targetsearch.client.WebFetchClient;
import com.targetsearch.client.WebSearchClient;
import com.targetsearch.model.collection.CollectionResult.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 第二步的任务独立工具会话；模型循环应在llmExecutor运行，真实HTTP只在sourceExecutor执行。 */
@Component
public class BiologyToolExecutor {
    private static final Logger log = LoggerFactory.getLogger(BiologyToolExecutor.class);
    private static final List<String> ENABLED = List.of(BiologyToolCatalog.SEARCH_PUBMED, BiologyToolCatalog.GET_PUBMED_DETAILS);
    private final PubMedClient pubmed;
    private final BiologyToolCatalog catalog;
    private final ExecutorService executor;
    private final int maxCalls;
    private final Duration timeout;
    private final StepSearchClient web;
    private final WebFetchClient fetcher;
    private final String fetchProvider;
    private final WebSearchClient searcher;
    private final String searchProvider;
    private final JsonMapper json = JsonMapper.builder().build();
    public record CallSummary(int attempts, int results, int cacheHits) {}
    private record CachedArticle(JsonNode row, RequestAudit audit) {}

    public BiologyToolExecutor(PubMedClient pubmed, BiologyToolCatalog catalog,
            ExecutorService executor, int maxCalls, Duration timeout) {
        this(pubmed, catalog, executor, maxCalls, timeout, null);
    }

    public BiologyToolExecutor(PubMedClient pubmed, BiologyToolCatalog catalog,
            ExecutorService executor, int maxCalls, Duration timeout, StepSearchClient web) {
        this(pubmed, catalog, executor, maxCalls, timeout, web, null, "step-search");
    }

    public BiologyToolExecutor(PubMedClient pubmed, BiologyToolCatalog catalog,
            ExecutorService executor, int maxCalls, Duration timeout, StepSearchClient web, WebFetchClient fetcher, String fetchProvider) {
        this(pubmed, catalog, executor, maxCalls, timeout, web, fetcher, fetchProvider, null, "step-search");
    }

    @Autowired
    public BiologyToolExecutor(PubMedClient pubmed, BiologyToolCatalog catalog,
            @Qualifier("sourceExecutor") ExecutorService executor,
            @Value("${research.biology-agent.max-tool-calls:6}") int maxCalls,
            @Value("${research.biology-agent.tool-timeout:PT25S}") Duration timeout, StepSearchClient web, WebFetchClient fetcher,
            @Value("${research.web-fetch.provider:local}") String fetchProvider, WebSearchClient searcher,
            @Value("${research.web-search.provider:searxng}") String searchProvider) {
        if (maxCalls < 1 || maxCalls > 12 || timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("生物学工具调用数须为1至12，超时须大于0且不超过60秒");
        if (!Set.of("local", "step-search").contains(fetchProvider)) throw new IllegalArgumentException("网页读取provider须为local或step-search");
        if (!Set.of("searxng", "step-search").contains(searchProvider)) throw new IllegalArgumentException("网页搜索provider须为searxng或step-search");
        this.pubmed = pubmed; this.catalog = catalog; this.executor = executor; this.maxCalls = maxCalls; this.timeout = timeout; this.web = web;
        this.fetcher = fetcher; this.fetchProvider = fetchProvider;
        this.searcher = searcher; this.searchProvider = searchProvider;
    }

    public Session open(String taskId, Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
        Objects.requireNonNull(identity, "identity不能为空");
        if (!geneTerm(identity.symbol()) || identity.taxonId() != 9606 || !identity.reviewed()
                || identity.uniprotAccession() == null || identity.uniprotAccession().isBlank())
            throw new IllegalArgumentException("生物学工具需要当前已核验的人类reviewed身份");
        return new Session(Objects.requireNonNull(taskId), identity, List.copyOf(sources), Objects.requireNonNull(cancelled));
    }

    public final class Session {
        private final String taskId;
        private final BooleanSupplier cancelled;
        private final String baseQuery;
        private final String symbol;
        private final List<String> enabledNames;
        private final Set<String> approvedUrls = new HashSet<>();
        private final Map<String, SourceResult> webCache = new HashMap<>();
        private final Set<String> candidates = new HashSet<>();
        private final Map<String, SourceResult> searches = new HashMap<>();
        private final Map<String, CachedArticle> articles = new HashMap<>();
        private final List<JsonNode> records = new ArrayList<>();
        private final List<RequestAudit> requests = new ArrayList<>();
        private int attempts, calls;
        private boolean complete = true, limited;
        private boolean webAccountBlocked;

        private Session(String taskId, Identity identity, List<SourceResult> sources, BooleanSupplier cancelled) {
            this.taskId = taskId; this.cancelled = cancelled; this.baseQuery = geneQuery(identity); this.symbol = identity.symbol();
            List<String> enabled = new ArrayList<>(ENABLED);
            if (searchConfigured()) enabled.add(BiologyToolCatalog.SEARCH_BIOLOGY_SOURCES);
            if (fetchProvider.equals("local") ? fetcher != null && fetcher.configured() : web != null && web.configured()) enabled.add(BiologyToolCatalog.READ_BIOLOGY_SOURCE);
            this.enabledNames = List.copyOf(enabled);
            approvedUrls.add("https://www.uniprot.org/uniprotkb/" + identity.uniprotAccession() + "/entry");
            for (SourceResult source : sources) {
                for (JsonNode row : source.records()) {
                    String url = row.path("_links").path("self").path("href").asText();
                    if (StepSearchClient.publicUrl(url)) approvedUrls.add(url);
                }
                if (source.source().equals("pubmed-search")) {
                    rememberCandidates(source);
                    String query = source.metadata().path("query").asText("");
                    if (usable(source) && !query.isBlank() && source.metadata().path("sort").asText().equals("relevance")) searches.put(query, source);
                } else if (source.source().equals("pubmed")) {
                    rememberCandidates(source);
                    rememberArticles(source);
                }
            }
        }

        public int maxCalls() { return maxCalls; }
        public synchronized boolean limitReached() { return calls >= maxCalls; }
        public synchronized CallSummary summary() {
            return new CallSummary(attempts, records.size(), (int) records.stream().filter(row -> row.path("cached").asBoolean()).count());
        }
        public ToolCallback[] callbacks() {
            return enabledNames.stream().map(name -> new ToolCallback() {
                @Override public ToolDefinition getToolDefinition() { return catalog.require(name).toSpringAiDefinition(); }
                @Override public String call(String input) { return execute(name, input); }
            }).toArray(ToolCallback[]::new);
        }
        public ObjectNode availability() {
            ObjectNode value = json.createObjectNode().put("selection", "MODEL_DECIDES").put("maxToolCalls", maxCalls)
                    .put("toolTimeoutMs", timeout.toMillis()).put("baseQuery", baseQuery)
                    .put("stepSearchConfigured", web != null && web.configured())
                    .put("webFetchProvider", fetchProvider)
                    .put("webSearchProvider", searchProvider).put("webSearchConfigured", searchConfigured())
                    .put("note", "允许零次调用；年度统计由固定流程执行。搜索与读取分别配置；本地网页读取不需要StepSearch订阅。网页不替代官方API，静态页面或搜索摘要不等于完整论文。");
            value.set("enabled", json.valueToTree(enabledNames));
            value.set("knownSourceUrls", json.valueToTree(approvedUrls.stream().sorted().limit(30).toList()));
            value.set("unavailable", json.valueToTree(catalog.definitions().stream().map(ModelToolDefinition::name).filter(name -> !enabledNames.contains(name)).toList()));
            return value;
        }

        /** 每次尝试均有开始/结束日志；参数正文和客户端异常正文不写入日志。 */
        private synchronized String execute(String name, String input) {
            int attempt = ++attempts;
            long start = System.nanoTime();
            String status = "FAILED", reason = "EXECUTION_FAILED", errorType = "-", evidenceId = "-";
            boolean cached = false;
            log.info("生物学工具开始 taskId={} tool={} call={} thread={}", taskId, name, attempt, Thread.currentThread().getName());
            try {
                checkCancelled();
                if (++calls > maxCalls) { status = "REJECTED"; reason = "CALL_LIMIT"; throw new ToolBudgetExceeded(); }
                ObjectNode arguments = json.createObjectNode();
                SourceResult result;
                reason = "NONE";
                try {
                    arguments = validate(name, input);
                    if (name.equals(BiologyToolCatalog.SEARCH_PUBMED)) {
                        String extra = arguments.path("query").asText();
                        String query = extra.isEmpty() ? baseQuery : "(" + baseQuery + ") AND (" + extra + ")";
                        int max = arguments.path("maxResults").asInt(20);
                        result = cachedSearch(query, max);
                        cached = result != null;
                        if (result == null) result = query(name, attempt, "pubmed-search", () -> pubmed.search(query, max, cancelled));
                        rememberCandidates(result);
                        if (usable(result) && !cached) searches.put(query, result);
                    } else if (name.equals(BiologyToolCatalog.GET_PUBMED_DETAILS)) {
                        List<String> ids = arguments.path("pmids").valueStream().map(JsonNode::asText).toList();
                        if (!candidates.containsAll(ids)) throw new IllegalArgumentException();
                        List<String> missing = ids.stream().filter(id -> !articles.containsKey(id)).toList();
                        cached = missing.isEmpty();
                        SourceResult fresh = missing.isEmpty() ? null
                                : query(name, attempt, "pubmed", () -> pubmed.fetchDetails(missing, cancelled));
                        if (fresh != null) {
                            if (fresh.records().stream().anyMatch(row -> !missing.contains(row.path("pmid").asText())))
                                throw new IllegalStateException("详情返回未请求的编号");
                            rememberArticles(fresh);
                        }
                        result = selectedDetails(ids, fresh);
                    } else {
                        boolean search = name.equals(BiologyToolCatalog.SEARCH_BIOLOGY_SOURCES);
                        boolean localSearch = search && searchProvider.equals("searxng");
                        boolean localRead = !search && fetchProvider.equals("local");
                        if (search ? !searchConfigured() : localRead ? fetcher == null || !fetcher.configured() : web == null || !web.configured()) throw new IllegalArgumentException();
                        String inputValue = search ? symbol + " " + arguments.path("query").asText() : arguments.path("url").asText();
                        int size = search ? arguments.path("maxResults").asInt() : arguments.path("maxCharacters").asInt();
                        if (!search && !approvedUrls.contains(inputValue)) throw new IllegalArgumentException();
                        String key = (search ? searchProvider : fetchProvider) + "|" + name + "|" + inputValue + "|" + size;
                        result = webCache.get(key); cached = result != null;
                        if (result == null) {
                            if (localSearch) result = query(name, attempt, "web-search", () -> searcher.search(inputValue, size, cancelled));
                            else if (localRead) result = query(name, attempt, "web-fetch", () -> fetcher.fetch(inputValue, size, cancelled));
                            else if (webAccountBlocked) result = failure("本次StepSearch已返回real_name_required；账号完成实名认证前不重复发起联网请求");
                            else result = query(name, attempt, "step-search", () -> search
                                    ? web.search(inputValue, size, cancelled) : web.fetch(inputValue, size, cancelled));
                        }
                        webAccountBlocked |= result.metadata().path("providerErrorType").asText().equals("real_name_required");
                        if (usable(result) && result.complete()) webCache.put(key, result);
                        if (search) for (JsonNode row : result.records()) for (JsonNode url : row.path("sourceUrls"))
                            if (url.isString() && StepSearchClient.publicUrl(url.asText())) approvedUrls.add(url.asText());
                    }
                } catch (CancellationException error) { throw error;
                } catch (IllegalArgumentException error) {
                    arguments = json.createObjectNode(); reason = "INVALID_ARGUMENT"; errorType = error.getClass().getSimpleName();
                    result = failure("工具参数或本任务候选范围校验未通过，未执行外部查询");
                } catch (RuntimeException error) {
                    checkCancelled();
                    reason = error instanceof ToolTimeout ? "TIMEOUT" : error instanceof RejectedExecutionException ? "EXECUTOR_REJECTED" : "EXECUTION_FAILED";
                    errorType = error.getClass().getSimpleName();
                    result = failure("工具执行失败或超时（" + error.getClass().getSimpleName() + "），未自动重试");
                }
                checkCancelled();
                if (reason.equals("NONE") && (result.status() == SourceStatus.FAILED || !result.complete()))
                    reason = result.status() == SourceStatus.FAILED ? "SOURCE_FAILED" : "SOURCE_INCOMPLETE";
                status = result.status().name();
                evidenceId = "biology-tools:" + (records.size() + 1);
                ObjectNode record = json.createObjectNode().put("evidenceId", evidenceId).put("toolName", name).put("call", attempt)
                        .put("status", status).put("complete", result.complete()).put("cached", cached).put("reason", reason)
                        .put("errorType", errorType).put("elapsedMs", elapsed(start));
                record.set("arguments", arguments.deepCopy()); record.set("result", json.valueToTree(result));
                if (!result.requests().isEmpty()) record.put("requestStartIndex", requests.size() + 1).put("requestCount", result.requests().size());
                if (name.equals(BiologyToolCatalog.SEARCH_PUBMED) && arguments.has("query")) {
                    String extra = arguments.path("query").asText();
                    String query = extra.isEmpty() ? baseQuery : "(" + baseQuery + ") AND (" + extra + ")";
                    record.putObject("_links").putObject("self").put("href", "https://pubmed.ncbi.nlm.nih.gov/?term=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
                } else if (name.equals(BiologyToolCatalog.READ_BIOLOGY_SOURCE) && arguments.has("url"))
                    record.putObject("_links").putObject("self").put("href", arguments.path("url").asText());
                else if (arguments.path("pmids").size() == 1)
                    record.putObject("_links").putObject("self").put("href", "https://pubmed.ncbi.nlm.nih.gov/" + arguments.path("pmids").get(0).asText() + "/");
                ObjectNode response = modelView(record);
                record.put("modelInputLimited", response.path("modelInputLimited").asBoolean());
                records.add(record); requests.addAll(result.requests());
                complete &= usable(result) && result.complete();
                return response.toString();
            } catch (CancellationException error) { status = "CANCELLED"; reason = "CANCELLED"; errorType = error.getClass().getSimpleName(); throw error;
            } catch (ToolBudgetExceeded error) { errorType = error.getClass().getSimpleName(); throw error;
            } finally {
                var event = status.equals("FAILED") || status.equals("REJECTED") || reason.equals("SOURCE_INCOMPLETE") ? log.atWarn() : log.atInfo();
                event.log("生物学工具结束 taskId={} tool={} call={} evidenceId={} status={} cached={} reason={} errorType={} elapsedMs={} thread={}",
                        taskId, name, attempt, evidenceId, status, cached, reason, errorType, elapsed(start), Thread.currentThread().getName());
            }
        }

        private ObjectNode validate(String name, String input) {
            if (input == null || input.length() > 4096) throw new IllegalArgumentException();
            JsonNode args;
            try { args = json.readTree(input); }
            catch (tools.jackson.core.JacksonException error) { throw new IllegalArgumentException(); }
            if (args == null || !args.isObject()) throw new IllegalArgumentException();
            JsonNode schema = catalog.require(name).parameters();
            for (JsonNode field : schema.path("required")) if (!args.has(field.asText())) throw new IllegalArgumentException();
            for (var field : args.properties()) if (!schema.path("properties").has(field.getKey())) throw new IllegalArgumentException();
            ObjectNode value = (ObjectNode) args.deepCopy();
            if (name.equals(BiologyToolCatalog.SEARCH_PUBMED)) {
                if (!value.path("query").isString()) throw new IllegalArgumentException();
                String query = value.path("query").asText();
                if (query.length() > 150 || query.chars().anyMatch(Character::isISOControl) || !balanced(query)) throw new IllegalArgumentException();
                value.put("query", query.trim());
                if (!value.has("maxResults")) value.put("maxResults", 20);
                JsonNode count = value.path("maxResults");
                if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 1 || count.asInt() > 50) throw new IllegalArgumentException();
            } else if (name.equals(BiologyToolCatalog.GET_PUBMED_DETAILS)) {
                JsonNode ids = value.path("pmids");
                if (!ids.isArray() || ids.isEmpty() || ids.size() > 10) throw new IllegalArgumentException();
                Set<String> seen = new HashSet<>();
                for (JsonNode id : ids) if (!id.isString() || !pmid(id.asText()) || !seen.add(id.asText())) throw new IllegalArgumentException();
            } else if (name.equals(BiologyToolCatalog.SEARCH_BIOLOGY_SOURCES)) {
                if (!value.path("query").isString() || value.path("query").asText().isBlank() || value.path("query").asText().length() > 300
                        || value.path("query").asText().chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
                if (!value.has("maxResults")) value.put("maxResults", 5);
                if (!value.path("maxResults").isIntegralNumber() || !value.path("maxResults").canConvertToInt()
                        || value.path("maxResults").asInt() < 1 || value.path("maxResults").asInt() > 10) throw new IllegalArgumentException();
            } else if (name.equals(BiologyToolCatalog.READ_BIOLOGY_SOURCE)) {
                if (!value.path("url").isString() || !StepSearchClient.publicUrl(value.path("url").asText())) throw new IllegalArgumentException();
                if (!value.has("maxCharacters")) value.put("maxCharacters", 8000);
                if (!value.path("maxCharacters").isIntegralNumber() || !value.path("maxCharacters").canConvertToInt()
                        || value.path("maxCharacters").asInt() < 1000 || value.path("maxCharacters").asInt() > 12000) throw new IllegalArgumentException();
            } else throw new IllegalArgumentException();
            return value;
        }

        private SourceResult cachedSearch(String query, int max) {
            SourceResult source = searches.get(query);
            if (source == null || !usable(source) || !source.complete() && source.records().size() < max) return null;
            List<JsonNode> rows = source.records().subList(0, Math.min(source.records().size(), max));
            ObjectNode metadata = (ObjectNode) source.metadata().deepCopy();
            metadata.put("maxResults", max).put("cacheScope", "same effective query, relevance order, selected candidate prefix");
            boolean all = source.complete() && rows.size() == source.total();
            return new SourceResult(source.source(), source.status(), all, source.total(), List.copyOf(rows), metadata, source.requests(), source.limitations());
        }

        private SourceResult selectedDetails(List<String> ids, SourceResult fresh) {
            List<RequestAudit> audits = fresh == null ? new ArrayList<>() : new ArrayList<>(fresh.requests());
            List<JsonNode> rows = new ArrayList<>();
            int reused = 0;
            Set<String> freshIds = new HashSet<>();
            if (fresh != null) fresh.records().forEach(row -> freshIds.add(row.path("pmid").asText()));
            for (String id : ids) {
                CachedArticle cached = articles.get(id);
                if (cached == null) continue;
                ObjectNode row = (ObjectNode) cached.row().deepCopy();
                row.remove("requestIndex");
                if (cached.audit() != null) {
                    int index = audits.indexOf(cached.audit());
                    if (index < 0) { index = audits.size(); audits.add(cached.audit()); }
                    row.put("requestIndex", index); // 沿用PubMedClient的0-based本地审计索引。
                }
                rows.add(row);
                if (!freshIds.contains(id)) reused++;
            }
            ObjectNode metadata = json.createObjectNode().put("totalMeaning", "requestedUniquePmids").put("cachedRecordCount", reused)
                    .put("auditScope", "本工具result.requests；requestIndex为0-based，缓存审计不代表新HTTP请求");
            metadata.set("requestedPmids", json.valueToTree(ids));
            if (fresh != null) metadata.set("freshMetadata", fresh.metadata().deepCopy());
            boolean all = rows.size() == ids.size() && (fresh == null || usable(fresh) && fresh.complete());
            return new SourceResult("pubmed", all ? SourceStatus.SUCCESS : SourceStatus.FAILED, all, ids.size(), List.copyOf(rows), metadata,
                    List.copyOf(audits), fresh == null ? List.of("仅复用本次已取得并完整解析的单篇XML记录；缓存不产生新HTTP请求。") : fresh.limitations());
        }

        private void rememberCandidates(SourceResult source) {
            source.records().forEach(row -> { String id = row.path("pmid").asText(); if (pmid(id)) {
                candidates.add(id); approvedUrls.add("https://pubmed.ncbi.nlm.nih.gov/" + id + "/");
            } });
        }
        private void rememberArticles(SourceResult source) {
            for (JsonNode row : source.records()) {
                String id = row.path("pmid").asText();
                if (!pmid(id) || !row.isObject() || !row.path("rawXml").isString() || row.path("rawXml").asText().isBlank()) continue;
                JsonNode position = row.path("requestIndex");
                int index = position.isIntegralNumber() && position.canConvertToInt() ? position.asInt() : -1;
                RequestAudit audit = index >= 0 && index < source.requests().size() ? source.requests().get(index) : null;
                articles.put(id, new CachedArticle(row.deepCopy(), audit));
            }
        }

        private SourceResult query(String name, int call, String source, Supplier<SourceResult> action) {
            Future<SourceResult> future = executor.submit(() -> {
                long start = System.nanoTime(); String status = "FAILED";
                log.info("生物学工具客户端开始 taskId={} tool={} call={} thread={}", taskId, name, call, Thread.currentThread().getName());
                try {
                    checkCancelled();
                    SourceResult result = Objects.requireNonNull(action.get());
                    if (!source.equals(result.source())) throw new IllegalStateException();
                    checkCancelled(); status = result.status().name(); return result;
                } catch (CancellationException error) { status = "CANCELLED"; throw error;
                } finally {
                    log.info("生物学工具客户端结束 taskId={} tool={} call={} status={} elapsedMs={} thread={}",
                            taskId, name, call, status, elapsed(start), Thread.currentThread().getName());
                }
            });
            long deadline = System.nanoTime() + timeout.toNanos();
            try {
                while (true) {
                    checkCancelled();
                    if (executor.isShutdown() && !future.isDone()) throw new RejectedExecutionException();
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new ToolTimeout();
                    try { return future.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS); }
                    catch (TimeoutException ignored) { }
                    catch (ExecutionException error) {
                        if (error.getCause() instanceof CancellationException cancellation) throw cancellation;
                        throw new IllegalStateException("生物学客户端执行异常");
                    }
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); throw new CancellationException("生物学工具等待被中断");
            } finally { if (!future.isDone()) future.cancel(true); }
        }

        private ObjectNode modelView(ObjectNode record) {
            ObjectNode response = record.deepCopy();
            ObjectNode result = (ObjectNode) response.path("result");
            result.remove("requests");
            if (result.path("metadata") instanceof ObjectNode metadata) metadata.remove(List.of("pages", "remoteInputSchema", "rawResponse"));
            for (JsonNode row : result.path("records")) if (row instanceof ObjectNode object) {
                object.remove(List.of("rawXml", "fullText"));
                if (object.path("textTruncated").asBoolean()) { response.put("modelInputLimited", true); limited = true; }
                int limit = record.path("arguments").path("maxCharacters").asInt(8000);
                for (JsonNode part : object.path("mcpResult").path("content")) if (part instanceof ObjectNode text && text.path("text").isString()
                        && text.path("text").asText().length() > limit) {
                    text.put("text", text.path("text").asText().substring(0, limit)).put("textTruncated", true);
                    response.put("modelInputLimited", true); limited = true;
                }
            }
            response.put("modelView", "structured_fields_only; rawXml, fullText, search pages and request audits are retained outside model input");
            if (response.toString().length() > 24_000) {
                response.remove("result");
                response.put("modelInputLimited", true).put("message", "结果超过模型输入上限；本条引用仅支持状态与缺口。原始数据已保留，可缩小PMID批次再次读取。");
                limited = true;
            }
            response.put("citationRule", "可引用[" + record.path("evidenceId").asText() + "]；只能引用实际提供的字段，失败或省略的数据不能作为科学结论依据。");
            return response;
        }

        public synchronized Set<String> references(Set<String> initial) {
            Set<String> result = new HashSet<>(initial);
            for (int i = 0; i < records.size(); i++) result.add("biology-tools:" + (i + 1));
            return Set.copyOf(result);
        }
        /** 复用已执行工具的模型视图，不暴露请求审计、原始XML或全文，不发出新请求。 */
        public synchronized List<JsonNode> modelEvidence() {
            return records.stream().map(record -> (JsonNode) modelView((ObjectNode) record)).toList();
        }
        public synchronized List<SourceResult> evidence() {
            if (records.isEmpty()) return List.of();
            List<JsonNode> snapshot = records.stream().map(JsonNode::deepCopy).toList();
            ObjectNode metadata = json.createObjectNode().put("recordUnit", "tool call").put("callCount", records.size())
                    .put("auditScope", "父requests按调用拼接；requestStartIndex为1-based。单次result.records的requestIndex指向该次result.requests，为0-based。");
            return List.of(new SourceResult("biology-tools", complete ? SourceStatus.SUCCESS : SourceStatus.FAILED, complete, records.size(), snapshot,
                    metadata, List.copyOf(requests), complete ? List.of() : List.of("部分工具调用失败或数据未完整取得；成功记录仍保留，未自动重试。")));
        }
        public synchronized List<InputCoverage> coverage() {
            return records.isEmpty() ? List.of() : List.of(new InputCoverage("biology-tools", records.size(), records.size(), true, limited,
                    records.size(), true, json.createObjectNode().put("scope", "tool_calls_only").put("rawXmlProvidedToModel", false)));
        }
        private void checkCancelled() {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("生物学工具已取消");
        }
    }

    private boolean searchConfigured() {
        return searchProvider.equals("searxng") ? searcher != null && searcher.configured() : web != null && web.configured();
    }

    private SourceResult failure(String message) {
        return new SourceResult("biology-tool-result", SourceStatus.FAILED, false, -1, List.of(), json.createObjectNode(), List.of(), List.of(message));
    }
    private static boolean usable(SourceResult source) { return Set.of(SourceStatus.SUCCESS, SourceStatus.NO_HITS).contains(source.status()); }
    private static boolean pmid(String value) { return value != null && value.matches("[1-9][0-9]{0,11}"); }
    private static boolean geneTerm(String value) { return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"); }
    private static String geneQuery(Identity identity) {
        LinkedHashMap<String, String> names = new LinkedHashMap<>();
        names.put(identity.symbol().toUpperCase(Locale.ROOT), identity.symbol());
        for (String alias : identity.aliases() == null ? List.<String>of() : identity.aliases())
            if (geneTerm(alias) && names.size() < 8) names.putIfAbsent(alias.toUpperCase(Locale.ROOT), alias);
        StringJoiner query = new StringJoiner(" OR ", "(", ")");
        names.values().forEach(name -> query.add("\"" + name + "\"[Title/Abstract]"));
        return query.toString();
    }
    private static boolean balanced(String query) {
        Deque<Character> stack = new ArrayDeque<>(); boolean quote = false;
        for (char value : query.toCharArray()) {
            if (value == '\\') return false;
            if (value == '"') quote = !quote;
            else if (!quote) {
                if (value == '(' || value == '[') stack.push(value);
                else if (value == ')' || value == ']') {
                    if (stack.isEmpty() || stack.pop() != (value == ')' ? '(' : '[')) return false;
                }
            }
        }
        return !quote && stack.isEmpty();
    }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
    public static class ToolBudgetExceeded extends RuntimeException {
        public ToolBudgetExceeded() { super("生物学工具调用次数达到上限"); }
    }
    private static class ToolTimeout extends RuntimeException {}
}
