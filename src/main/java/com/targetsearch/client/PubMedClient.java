package com.targetsearch.client;

import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.SourceResult;
import com.targetsearch.model.collection.CollectionResult.SourceStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.w3c.dom.*;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.xpath.XPathFactory;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * PubMed官方E-utilities同步客户端；线程调度和靶点别名/物种检索式由上层负责。
 * ESearch查询数量及PMID，EFetch获取XML题录和摘要（不是论文全文，也不是引用次数）。
 * 文档：https://www.ncbi.nlm.nih.gov/books/NBK25499/
 */
@Component
public class PubMedClient {
    private static final Logger log = LoggerFactory.getLogger(PubMedClient.class);
    private static final String BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils";
    private static final Duration BUDGET = Duration.ofSeconds(120);
    private final OfficialApiHttpClient http;
    private final CollectionProperties properties;
    private final Clock clock;

    @Autowired
    public PubMedClient(OfficialApiHttpClient http, CollectionProperties properties) {
        this(http, properties, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    PubMedClient(OfficialApiHttpClient http, CollectionProperties properties, Clock clock) {
        if (properties.getPubmedMaxRetries() < 0 || properties.getPubmedMaxRetries() > 3
                || properties.getPubmedRetryDelay() == null || properties.getPubmedRetryDelay().isNegative()
                || properties.getPubmedRetryDelay().isZero() || properties.getPubmedRetryDelay().compareTo(Duration.ofSeconds(10)) > 0)
            throw new IllegalArgumentException("PubMed最多重试0至3次，初始等待须大于0且不超过10秒");
        this.http = http; this.properties = properties; this.clock = clock;
    }

    /** 最近25个完整日历年，不将当年不完整数据与全年直接比较。query是完整Entrez检索式。 */
    public SourceResult collectAnnualCounts(String query) {
        return collectAnnualCounts(query, () -> false);
    }

    public SourceResult collectAnnualCounts(String query, BooleanSupplier cancelled) {
        int last = LocalDate.now(clock).getYear() - 1;
        return collectAnnualCounts(query, last - 24, last, cancelled);
    }

    public SourceResult collectAnnualCounts(String query, int firstYear, int lastYear) {
        return collectAnnualCounts(query, firstYear, lastYear, () -> false);
    }

    public SourceResult collectAnnualCounts(String query, int firstYear, int lastYear, BooleanSupplier cancelled) {
        SourceResult result = collect("pubmed-annual", "annual-counts", cancelled, b -> {
            String term = term(b, query);
            int currentYear = LocalDate.now(clock).getYear();
            b.require(firstYear >= 1800 && lastYear >= firstYear && lastYear <= currentYear
                    && lastYear - firstYear < 50, "PubMed年份范围无效：最多50年，不允许未来年份");
            b.total = lastYear - firstYear + 1L; // total表示应取得的年度测量行，不是独立论文总数。
            b.metadata.put("query", term).put("firstYear", firstYear).put("lastYear", lastYear)
                    .put("dateType", "pdat").put("totalMeaning", "requestedYearRows")
                    .put("calendarZone", clock.getZone().getId()).put("asOfDate", LocalDate.now(clock).toString());
            b.limitations.add("按发表日期pdat逐年查询；同一论文的电子/印刷日期可能跨年，年度数之和不是去重论文总数。统计随PubMed补录而变化。");
            b.limitations.add("发文量反映此检索式的命中数量，不能单独证明发现年份、科学质量或进场时机；别名遗漏与歧义需另行核验。");
            for (int year = firstYear; year <= lastYear; year++) {
                checkCancelled(cancelled);
                String start = year + "/01/01", end = year == currentYear ? LocalDate.now(clock).toString().replace('-', '/') : year + "/12/31";
                URI uri = endpoint(b, "esearch.fcgi", Map.of("term", term, "retmax", "0", "datetype", "pdat", "mindate", start, "maxdate", end, "retmode", "json"));
                JsonNode raw = request(b, cancelled, () -> http.get(uri, b.requests, properties.getTimeout(), BUDGET));
                checkCancelled(cancelled);
                JsonNode search = searchResult(b, raw);
                long count = count(b, search.path("count"));
                ObjectNode row = b.metadata.objectNode().put("year", year).put("count", count)
                        .put("periodComplete", year < currentYear).put("startDate", start).put("endDate", end)
                        .put("requestIndex", b.requests.size() - 1);
                row.set("rawResponse", raw);
                row.putObject("_links").putObject("self").put("href", publicQuery("(" + term + ") AND " + start + ":" + end + "[pdat]"));
                b.records.add(row);
            }
            b.complete = true;
        });
        // 缺失年份显式列出，不能把失败/未请求的年份填成0。
        ObjectNode metadata = (ObjectNode) result.metadata();
        var missing = metadata.putArray("missingYears");
        if (metadata.has("firstYear")) {
            Set<Integer> obtained = new HashSet<>();
            result.records().forEach(row -> obtained.add(row.path("year").asInt()));
            for (int year = firstYear; year <= lastYear; year++) if (!obtained.contains(year)) missing.add(year);
        }
        metadata.put("collectedYears", result.records().size());
        return result;
    }

    public SourceResult search(String query, int maxResults) { return search(query, maxResults, () -> false); }

    /** 默认按相关性排序，只取得有界候选PMID；达到上限仍保留官方count，complete=false。 */
    public SourceResult search(String query, int maxResults, BooleanSupplier cancelled) {
        return collect("pubmed-search", "search", cancelled, b -> {
            String term = term(b, query);
            b.require(maxResults >= 1 && maxResults <= 1000, "PubMed候选数须为1至1000");
            int size = pageSize(b), maxPages = properties.getMaxPages();
            b.require(maxPages >= 1 && maxPages <= 20, "PubMed分页上限须为1至20");
            b.metadata.put("query", term).put("sort", "relevance").put("maxResults", maxResults)
                    .put("pageSize", size).put("maxPages", maxPages).put("totalMeaning", "matchingPublications");
            b.limitations.add("检索式由调用方提供，不自动添加靶点别名或物种过滤；候选相关性排序不代表高引用或科学证据强度。");
            var pages = b.metadata.putArray("pages");
            Set<String> seen = new HashSet<>();
            for (int page = 0; page < maxPages && b.records.size() < maxResults; page++) {
                checkCancelled(cancelled);
                int start = b.records.size(), requested = Math.min(size, maxResults - start);
                URI uri = endpoint(b, "esearch.fcgi", Map.of("term", term, "retmode", "json", "sort", "relevance",
                        "retstart", String.valueOf(start), "retmax", String.valueOf(requested)));
                JsonNode raw = request(b, cancelled, () -> http.get(uri, b.requests, properties.getTimeout(), BUDGET));
                checkCancelled(cancelled);
                JsonNode search = searchResult(b, raw);
                long total = count(b, search.path("count"));
                if (page == 0) b.total = total;
                else b.require(total == b.total, "PubMed分页总数发生变化；不能标记为完整");
                JsonNode ids = search.path("idlist");
                b.require(ids.isArray() && ids.size() <= requested && start + (long) ids.size() <= total,
                        "PubMed的idlist缺失、格式或数量异常");
                if (search.has("retstart")) b.require(count(b, search.path("retstart")) == start, "PubMed返回分页位置不一致");
                pages.addObject().put("requestIndex", b.requests.size() - 1).set("rawResponse", raw);
                for (JsonNode id : ids) {
                    String pmid = id.asText();
                    b.require(id.isString() && validPmid(pmid), "PubMed返回无效PMID");
                    b.require(seen.add(pmid), "PubMed分页出现重复PMID；不能标记为完整");
                    ObjectNode row = b.metadata.objectNode().put("pmid", pmid).put("requestIndex", b.requests.size() - 1);
                    row.putObject("_links").putObject("self").put("href", "https://pubmed.ncbi.nlm.nih.gov/" + pmid + "/");
                    b.records.add(row);
                }
                if (b.records.size() == total) { b.complete = true; return; }
                b.require(!ids.isEmpty(), "PubMed分页提前返回空记录；结果未完整采集");
            }
            b.limitations.add("达到候选数或分页上限；已取得的PMID不代表全部命中文献。PubMed ESearch也不支持直接翻取超过前10000条的结果。");
        });
    }

    public SourceResult fetchDetails(List<String> pmids) { return fetchDetails(pmids, () -> false); }

    /** 最多200个PMID，分批获取实际摘要和题录；保留每篇XML记录并按调用方去重后的顺序返回。 */
    public SourceResult fetchDetails(List<String> pmids, BooleanSupplier cancelled) {
        return collect("pubmed", "fetch-details", cancelled, b -> {
            b.require(pmids != null && !pmids.isEmpty() && pmids.size() <= 200, "PubMed详情须提供1至200个PMID");
            b.require(pmids.stream().allMatch(PubMedClient::validPmid), "PubMed详情包含无效PMID，未执行请求");
            List<String> ids = new ArrayList<>(new LinkedHashSet<>(pmids));
            b.total = ids.size();
            b.metadata.put("totalMeaning", "requestedUniquePmids");
            var requestedIds = b.metadata.putArray("requestedPmids");
            ids.forEach(requestedIds::add);
            b.limitations.add("EFetch返回PubMed题录和可用摘要，不是论文全文；缺少摘要或DOI不代表论文不存在，也不提供被引次数。");
            int size = pageSize(b);
            for (int start = 0; start < ids.size(); start += size) {
                checkCancelled(cancelled);
                List<String> batch = ids.subList(start, Math.min(ids.size(), start + size));
                URI uri = endpoint(b, "efetch.fcgi", Map.of("id", String.join(",", batch), "retmode", "xml"));
                String xml = request(b, cancelled, () -> http.getXml(uri, b.requests, properties.getTimeout(), BUDGET));
                checkCancelled(cancelled);
                Map<String, ObjectNode> found = parseArticles(b, xml, new HashSet<>(batch));
                for (String id : batch) if (found.containsKey(id)) {
                    found.get(id).put("requestIndex", b.requests.size() - 1);
                    b.records.add(found.get(id));
                }
                b.require(found.size() == batch.size(), "PubMed详情缺少部分请求的PMID；已保留返回的记录");
            }
            b.complete = true;
        });
    }

    private SourceResult collect(String source, String operation, BooleanSupplier cancelled, Consumer<SourceBuffer> action) {
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        SourceBuffer b = new SourceBuffer(source);
        b.metadata.put("operation", operation).put("maxRetriesPerRequest", properties.getPubmedMaxRetries())
                .put("retryCount", 0).put("retryInitialDelayMs", properties.getPubmedRetryDelay().toMillis());
        b.metadata.putArray("retryEvents");
        long start = System.nanoTime();
        String state = "FAILED";
        log.info("PubMed采集开始 operation={} thread={}", operation, Thread.currentThread().getName());
        try {
            checkCancelled(cancelled);
            action.accept(b);
            checkCancelled(cancelled);
            state = b.complete && b.records.isEmpty() ? "NO_HITS" : "SUCCESS";
        } catch (CancellationException error) { state = "CANCELLED"; throw error;
        } catch (RuntimeException error) {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) { state = "CANCELLED"; throw new CancellationException("PubMed采集已取消"); }
            b.status = SourceStatus.FAILED;
            b.complete = false;
            b.limitations.add(error instanceof OfficialApiHttpClient.ApiFailure ? error.getMessage()
                    : "PubMed响应或配置异常（" + error.getClass().getSimpleName() + "）");
            log.warn("PubMed采集失败 operation={} records={} requests={} retries={} errorType={} reason={}", operation,
                    b.records.size(), b.requests.size(), b.metadata.path("retryCount").asInt(), error.getClass().getSimpleName(),
                    error instanceof OfficialApiHttpClient.ApiFailure ? error.getMessage() : "RESPONSE_OR_CONFIGURATION_INVALID");
        } finally {
            log.info("PubMed采集结束 operation={} status={} complete={} records={} requests={} elapsedMs={} thread={}", operation,
                    state, b.complete, b.records.size(), b.requests.size(), (System.nanoTime() - start) / 1_000_000, Thread.currentThread().getName());
        }
        return b.result();
    }

    /** 仅重试同一GET的临时传输/HTTP失败；解析、参数、缺配置错误不重试，不重跑已成功年度或批次。 */
    private <T> T request(SourceBuffer b, BooleanSupplier cancelled, Supplier<T> call) {
        for (int attempt = 1; ; attempt++) {
            checkCancelled(cancelled);
            try {
                T value = call.get();
                if (attempt > 1) log.info("PubMed重试恢复 source={} attempt={} requestIndex={} thread={}",
                        b.source, attempt, b.requests.size() - 1, Thread.currentThread().getName());
                return value;
            } catch (OfficialApiHttpClient.ApiFailure failure) {
                checkCancelled(cancelled);
                Duration backoff = properties.getPubmedRetryDelay().multipliedBy(1L << Math.min(attempt - 1, 3));
                if (backoff.compareTo(Duration.ofSeconds(30)) > 0) backoff = Duration.ofSeconds(30);
                Duration delay = failure.retryAfter().compareTo(backoff) > 0 ? failure.retryAfter() : backoff;
                Duration remaining = b.requests.isEmpty() ? BUDGET
                        : BUDGET.minus(Duration.between(b.requests.get(0).requestedAt(), Instant.now()));
                String decision = !failure.retryable() ? "NOT_RETRYABLE"
                        : attempt > properties.getPubmedMaxRetries() ? "RETRIES_EXHAUSTED"
                        : delay.compareTo(Duration.ofSeconds(30)) > 0 ? "RETRY_AFTER_TOO_LONG"
                        : remaining.compareTo(delay) <= 0 ? "SOURCE_BUDGET_EXHAUSTED" : "RETRY_SCHEDULED";
                int index = b.requests.size() - 1;
                int httpStatus = index >= 0 ? b.requests.get(index).httpStatus() : 0;
                b.metadata.withArray("retryEvents").addObject().put("failedRequestIndex", index).put("attempt", attempt)
                        .put("httpStatus", httpStatus).put("decision", decision)
                        .put("delayMs", delay.compareTo(Duration.ofSeconds(30)) > 0 ? -1 : delay.toMillis());
                if (!decision.equals("RETRY_SCHEDULED")) {
                    b.metadata.put("retryStopReason", decision);
                    log.warn("PubMed停止重试 source={} attempt={} requestIndex={} httpStatus={} reason={} thread={}",
                            b.source, attempt, index, httpStatus, decision, Thread.currentThread().getName());
                    throw failure;
                }
                b.metadata.put("retryCount", b.metadata.path("retryCount").asInt() + 1);
                log.warn("PubMed等待重试 source={} retry={}/{} nextAttempt={} requestIndex={} httpStatus={} delayMs={} thread={}",
                        b.source, attempt, properties.getPubmedMaxRetries(), attempt + 1, index, httpStatus, delay.toMillis(), Thread.currentThread().getName());
                long deadline = System.nanoTime() + delay.toNanos();
                while (true) {
                    checkCancelled(cancelled);
                    long nanos = deadline - System.nanoTime();
                    if (nanos <= 0) break;
                    try { TimeUnit.NANOSECONDS.sleep(Math.min(nanos, TimeUnit.MILLISECONDS.toNanos(100))); }
                    catch (InterruptedException error) {
                        Thread.currentThread().interrupt(); throw new CancellationException("PubMed重试等待被中断");
                    }
                }
            }
        }
    }

    private JsonNode searchResult(SourceBuffer b, JsonNode raw) {
        b.require(raw.isObject() && !raw.has("error"), "PubMed ESearch返回错误或响应格式异常");
        JsonNode result = raw.path("esearchresult");
        b.require(result.isObject() && !result.has("error") && (!result.has("errorlist") || result.path("errorlist").isEmpty()),
                "PubMed ESearch返回错误信息，不能作为可靠统计");
        if (result.has("warninglist") && !result.path("warninglist").isEmpty()
                && !b.metadata.path("hasQueryWarnings").asBoolean()) {
            b.metadata.put("hasQueryWarnings", true);
            b.limitations.add("PubMed返回检索警告，详见rawResponse.warninglist及querytranslation；检索范围可能与原始意图不同。");
        }
        return result;
    }

    private long count(SourceBuffer b, JsonNode value) {
        b.require(value.isString() && value.asText().matches("[0-9]+") || value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0,
                "PubMed缺少有效的非负整数count或分页位置");
        try { return Long.parseLong(value.asText()); }
        catch (NumberFormatException error) { throw new OfficialApiHttpClient.ApiFailure("PubMed数量超出有效整数范围"); }
    }

    private String term(SourceBuffer b, String query) {
        String value = query == null ? "" : query.trim();
        b.require(!value.isEmpty() && value.length() <= 1000 && query.chars().noneMatch(Character::isISOControl), "PubMed检索式须为1至1000字符且不含控制字符");
        return value;
    }

    private int pageSize(SourceBuffer b) {
        int size = properties.getPageSize();
        b.require(size >= 1 && size <= 100, "PubMed每批数量须为1至100");
        return size;
    }

    private URI endpoint(SourceBuffer b, String utility, Map<String, String> parameters) {
        String base = properties.getEndpoints().getOrDefault("pubmed", BASE);
        URI root = URI.create(Objects.requireNonNull(base));
        b.require(root.getHost() != null && Set.of("https", "http").contains(root.getScheme())
                && root.getUserInfo() == null && root.getQuery() == null && root.getFragment() == null, "PubMed端点配置无效");
        StringJoiner query = new StringJoiner("&");
        query.add("db=pubmed").add("tool=TargetSearch");
        new TreeMap<>(parameters).forEach((key, value) -> query.add(key + "=" + encode(value)));
        return URI.create(base.replaceAll("/+$", "") + "/" + utility + "?" + query);
    }

    private Map<String, ObjectNode> parseArticles(SourceBuffer b, String xml, Set<String> requested) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> { throw new SAXException("不允许读取外部XML资源"); });
            builder.setErrorHandler(new DefaultHandler() {
                @Override public void error(org.xml.sax.SAXParseException error) throws SAXException { throw error; }
                @Override public void fatalError(org.xml.sax.SAXParseException error) throws SAXException { throw error; }
            });
            Document document = builder.parse(new InputSource(new StringReader(xml)));
            b.require(document.getDoctype() == null || document.getDoctype().getInternalSubset() == null
                    || document.getDoctype().getInternalSubset().isBlank(), "PubMed XML不允许内联DTD实体定义");
            Element root = document.getDocumentElement();
            b.require(root.getTagName().equals("PubmedArticleSet"), "PubMed EFetch未返回PubmedArticleSet");
            Map<String, ObjectNode> found = new HashMap<>();
            var xpath = XPathFactory.newInstance().newXPath();
            for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (!(node instanceof Element article)) continue;
                b.require(Set.of("PubmedArticle", "PubmedBookArticle").contains(article.getTagName()), "PubMed EFetch包含未知记录或错误信息");
                boolean book = article.getTagName().equals("PubmedBookArticle");
                String prefix = book ? "BookDocument" : "MedlineCitation";
                String pmid = xpath.evaluate(prefix + "/PMID", article).trim();
                b.require(validPmid(pmid) && requested.contains(pmid) && !found.containsKey(pmid), "PubMed EFetch返回无效、重复或未请求的PMID");
                String detail = prefix + (book ? "" : "/Article");
                ObjectNode row = b.metadata.objectNode().put("pmid", pmid).put("recordType", article.getTagName())
                        .put("title", xpath.evaluate(detail + "/ArticleTitle", article).trim())
                        .put("journal", xpath.evaluate(detail + (book ? "/Book/BookTitle" : "/Journal/Title"), article).trim());
                String datePath = detail + (book ? "/Book/PubDate" : "/Journal/JournalIssue/PubDate");
                ObjectNode date = row.putObject("publicationDate");
                for (String field : List.of("Year", "Month", "Day", "Season", "MedlineDate"))
                    date.put(field, xpath.evaluate(datePath + "/" + field, article).trim());
                var abstracts = row.putArray("abstract");
                NodeList texts = article.getElementsByTagName("AbstractText");
                for (int i = 0; i < texts.getLength(); i++) {
                    Element part = (Element) texts.item(i);
                    abstracts.addObject().put("label", part.getAttribute("Label")).put("nlmCategory", part.getAttribute("NlmCategory"))
                            .put("text", part.getTextContent().trim());
                }
                row.put("abstractAvailable", !abstracts.isEmpty());
                var articleIds = row.putArray("articleIds");
                NodeList identifiers = article.getElementsByTagName("ArticleId");
                for (int i = 0; i < identifiers.getLength(); i++) {
                    Element id = (Element) identifiers.item(i);
                    articleIds.addObject().put("type", id.getAttribute("IdType")).put("value", id.getTextContent().trim());
                }
                row.put("doi", xpath.evaluate("(.//ArticleId[@IdType='doi'])[1]", article).trim());
                row.putObject("_links").putObject("self").put("href", "https://pubmed.ncbi.nlm.nih.gov/" + pmid + "/");
                TransformerFactory serializers = TransformerFactory.newInstance();
                serializers.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                serializers.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                serializers.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
                StringWriter original = new StringWriter();
                serializers.newTransformer().transform(new DOMSource(article), new StreamResult(original));
                row.put("rawXml", original.toString());
                found.put(pmid, row);
            }
            return found;
        } catch (OfficialApiHttpClient.ApiFailure error) { throw error;
        } catch (Exception error) { throw new OfficialApiHttpClient.ApiFailure("PubMed XML解析失败（" + error.getClass().getSimpleName() + "）"); }
    }

    private static boolean validPmid(String id) { return id != null && id.matches("[1-9][0-9]{0,11}"); }
    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }
    private static String publicQuery(String term) { return "https://pubmed.ncbi.nlm.nih.gov/?term=" + encode(term); }
    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("PubMed采集已取消，不再启动后续请求");
    }
}
