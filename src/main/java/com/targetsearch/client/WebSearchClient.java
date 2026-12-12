package com.targetsearch.client;

import com.targetsearch.model.collection.CollectionResult.*;
import org.jsoup.Jsoup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** 自托管SearXNG的首屏候选检索；结果URL用于后续WebFetch，摘要不能代替正文。 */
@Component
public class WebSearchClient {
    private static final Logger log = LoggerFactory.getLogger(WebSearchClient.class);
    private final boolean enabled;
    private final URI endpoint;
    private final Duration timeout;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http;

    public WebSearchClient(@Value("${research.web-search.enabled:true}") boolean enabled,
            @Value("${research.web-search.url:http://127.0.0.1:8888}") String baseUrl,
            @Value("${research.web-search.timeout:PT20S}") Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("网页搜索超时须大于0且不超过60秒");
        URI base;
        try { base = URI.create(baseUrl); } catch (RuntimeException error) { throw new IllegalArgumentException("搜索后端URL无效"); }
        // 端点来自服务端配置，允许本机部署；模型不能传入端点、认证头或任意内网URL。
        if (!Set.of("http", "https").contains(base.getScheme()) || base.getHost() == null
                || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
                || base.getPort() == 0 || base.getPort() > 65535)
            throw new IllegalArgumentException("搜索后端须为无凭据、无查询参数的HTTP(S)基础URL");
        this.enabled = enabled; this.timeout = timeout;
        this.endpoint = URI.create(base.toString().replaceAll("/+$", "") + "/search");
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 已配置不等于后端健康；真实连接错误通过FAILED及审计返回。 */
    public boolean configured() { return enabled; }
    public SourceResult search(String query, int maxResults) { return search(query, maxResults, () -> false); }

    public SourceResult search(String query, int maxResults, BooleanSupplier cancelled) {
        if (query == null || query.isBlank() || query.length() > 600 || query.chars().anyMatch(Character::isISOControl)
                || maxResults < 1 || maxResults > 10 || cancelled == null) throw new IllegalArgumentException("搜索词须为1至600字符，结果数须为1至10");
        SourceBuffer out = new SourceBuffer("web-search");
        out.metadata.put("provider", "searxng").put("query", query.trim()).put("maxResults", maxResults).put("page", 1)
                .put("scope", "first_page_candidates").put("totalMeaning", "selectedCandidates; not global web hit count")
                .put("completeMeaning", "bounded candidate request processed with no reported engine or record loss; not exhaustive web coverage");
        out.limitations.add("仅检索首屏并返回指定数量候选；搜索摘要用于发现线索，不等于已读取网页或论文全文，不能推断全网无相关证据。");
        long start = System.nanoTime(); String reason = "NONE", status = "FAILED";
        log.info("网页搜索开始 provider=searxng maxResults={} thread={}", maxResults, Thread.currentThread().getName());
        CompletableFuture<HttpResponse<byte[]>> pending = null;
        AtomicInteger observedStatus = new AtomicInteger();
        URI uri = URI.create(endpoint + "?q=" + URLEncoder.encode(query.trim(), StandardCharsets.UTF_8) + "&format=json&pageno=1");
        Instant requested = Instant.now();
        try {
            checkCancelled(cancelled);
            if (!enabled) {
                out.status = SourceStatus.NOT_CONFIGURED; reason = "DISABLED";
                out.limitations.add("SearXNG搜索已禁用，未发起HTTP请求。"); return finish(out, uri, requested, observedStatus.get(), reason);
            }
            long deadline = System.nanoTime() + timeout.toNanos();
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "application/json")
                    .header("User-Agent", "TargetSearch/0.1").GET().build();
            out.requests.add(new RequestAudit("GET", uri.toString(), null, requested, null, 0, "未提供"));
            pending = http.sendAsync(request, info -> { observedStatus.set(info.statusCode()); return new OfficialApiHttpClient.LimitedBodySubscriber(); });
            HttpResponse<byte[]> response;
            while (true) {
                checkCancelled(cancelled);
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new SearchFailure("TIMEOUT");
                try { response = pending.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS); break; }
                catch (TimeoutException ignored) { }
            }
            int code = response.statusCode();
            if (code < 200 || code >= 300) throw new SearchFailure("HTTP_" + code);
            String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (!type.equalsIgnoreCase("application/json") && !type.toLowerCase(java.util.Locale.ROOT).endsWith("+json"))
                throw new SearchFailure("EXPECTED_JSON");
            JsonNode root;
            try { root = json.readTree(response.body()); } catch (RuntimeException error) { throw new SearchFailure("INVALID_JSON"); }
            if (root == null || !root.isObject() || !root.path("results").isArray()
                    || root.has("unresponsive_engines") && !root.path("unresponsive_engines").isArray()
                    || root.hasNonNull("error") || root.hasNonNull("errors")) throw new SearchFailure("INVALID_RESPONSE");
            out.metadata.set("rawResponse", root.deepCopy());
            if (root.path("unresponsive_engines").isArray()) out.metadata.set("unresponsiveEngines", root.path("unresponsive_engines").deepCopy());
            int received = root.path("results").size(), rejected = 0, duplicates = 0, valid = 0;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < received; i++) {
                checkCancelled(cancelled);
                JsonNode hit = root.path("results").get(i);
                if (!hit.isObject() || !hit.path("url").isString() || !hit.path("title").isString()
                        || hit.hasNonNull("content") && !hit.path("content").isString()) { rejected++; continue; }
                String url;
                try { url = WebFetchClient.checkedUri(hit.path("url").asText()).toString(); }
                catch (RuntimeException error) { rejected++; continue; }
                String title = plain(hit.path("title").asText());
                if (title.isBlank()) { rejected++; continue; }
                if (!seen.add(url)) { duplicates++; continue; }
                valid++;
                if (out.records.size() >= maxResults) continue;
                String snippet = plain(hit.path("content").asText(""));
                ObjectNode row = json.createObjectNode().put("title", prefix(title, 500)).put("url", url)
                        .put("text", prefix(snippet, 2000)).put("textTruncated", snippet.length() > 2000)
                        .put("titleTruncated", title.length() > 500).put("backendRank", i + 1).put("requestIndex", 0)
                        .put("retrievedAt", Instant.now().toString());
                row.putArray("sourceUrls").add(url); row.putObject("_links").putObject("self").put("href", url);
                for (String field : new String[]{"engine", "engines", "publishedDate", "score"})
                    if (hit.has(field)) row.set(field, hit.path(field).deepCopy());
                out.records.add(row);
            }
            out.metadata.put("receivedResults", received).put("selectedResults", out.records.size()).put("rejectedResults", rejected)
                    .put("duplicateResults", duplicates).put("selectionTruncated", valid > maxResults);
            if (root.path("number_of_results").isNumber()) out.metadata.set("approximateBackendTotal", root.path("number_of_results").deepCopy());
            boolean engineFailure = root.path("unresponsive_engines").isArray() && !root.path("unresponsive_engines").isEmpty();
            out.total = out.records.size();
            out.complete = rejected == 0 && !engineFailure;
            if (engineFailure) out.limitations.add("部分上游引擎未响应；已保留其他引擎返回的候选，不能将空结果解释为无证据。");
            if (rejected > 0) out.limitations.add("已丢弃不符合记录格式或公开URL要求的候选，数量见rejectedResults。");
            if (out.records.isEmpty() && !out.complete) out.status = SourceStatus.FAILED;
            reason = out.complete ? "NONE" : "PARTIAL_RESULTS";
            return finish(out, uri, requested, observedStatus.get(), reason);
        } catch (CancellationException error) { status = "CANCELLED"; reason = "CANCELLED"; throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt(); status = "CANCELLED"; reason = "CANCELLED";
            throw new CancellationException("网页搜索已中断");
        } catch (Exception error) {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
                status = "CANCELLED"; reason = "CANCELLED"; throw new CancellationException("网页搜索已取消");
            }
            reason = error instanceof SearchFailure failure ? failure.reason
                    : error instanceof ExecutionException && error.getCause() instanceof HttpTimeoutException ? "TIMEOUT" : "CONNECTION_OR_BODY_FAILED";
            out.status = SourceStatus.FAILED; out.complete = false;
            out.limitations.add("SearXNG搜索失败（" + reason + "），未自动重试或切换计费服务。"
                    + (reason.equals("HTTP_403") ? "请检查后端search.formats是否启用json。" : ""));
            return finish(out, uri, requested, observedStatus.get(), reason);
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
            if (!out.requests.isEmpty()) out.requests.set(0, new RequestAudit("GET", uri.toString(), null, requested, Instant.now(), observedStatus.get(), "未提供"));
            out.metadata.put("failureReason", reason);
            if (!status.equals("CANCELLED")) status = out.result().status().name();
            log.info("网页搜索结束 provider=searxng status={} reason={} records={} elapsedMs={} thread={}",
                    status, reason, out.records.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), Thread.currentThread().getName());
        }
    }

    private SourceResult finish(SourceBuffer out, URI uri, Instant requested, int status, String reason) {
        if (!out.requests.isEmpty()) out.requests.set(0, new RequestAudit("GET", uri.toString(), null, requested, Instant.now(), status, "未提供"));
        out.metadata.put("failureReason", reason);
        return out.result();
    }

    private static String plain(String value) { return Jsoup.parse(value).text(); }
    private static String prefix(String value, int length) { return value.substring(0, Math.min(value.length(), length)); }
    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("网页搜索已取消");
    }
    private static class SearchFailure extends RuntimeException {
        private final String reason;
        private SearchFailure(String reason) { this.reason = reason; }
    }
}
