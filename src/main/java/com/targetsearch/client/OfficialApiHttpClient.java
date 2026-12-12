package com.targetsearch.client;

import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.RequestAudit;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

@Component
public class OfficialApiHttpClient {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    private final CollectionProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();
    private long nextNcbi;
    private long nextGwas;

    public OfficialApiHttpClient(CollectionProperties properties) {
        this.properties = properties;
        if (properties.getNcbiMinInterval() == null || properties.getNcbiMinInterval().compareTo(Duration.ofMillis(400)) < 0
                || properties.getNcbiMinInterval().compareTo(Duration.ofSeconds(10)) > 0)
            throw new IllegalArgumentException("NCBI请求最小间隔须为400ms至10s");
        if (properties.getPageSize() < 1 || properties.getPageSize() > 100
                || properties.getMaxPages() < 1 || properties.getMaxPages() > 20
                || properties.getTimeout().isNegative() || properties.getTimeout().isZero()
                || properties.getTimeout().toSeconds() > 60) {
            throw new IllegalArgumentException("采集配置无效：page-size=1–100，max-pages=1–20，timeout>0且不超过60s");
        }
        if (properties.getGwasTimeout().isZero() || properties.getGwasTimeout().isNegative()
                || properties.getGwasTimeout().compareTo(Duration.ofSeconds(60)) > 0
                || properties.getGwasBudget().compareTo(properties.getGwasTimeout()) < 0
                || properties.getGwasBudget().compareTo(Duration.ofSeconds(180)) > 0
                || properties.getGwasMaxAttempts() < 1 || properties.getGwasMaxAttempts() > 3)
            throw new IllegalArgumentException("GWAS配置无效：timeout>0且不超过60s，budget>=timeout且不超过180s，max-attempts=1–3");
    }

    public JsonNode get(URI uri, List<RequestAudit> audit) {
        return exchange(uri, null, Map.of(), audit);
    }

    public JsonNode exchange(URI uri, Object body, Map<String, String> headers, List<RequestAudit> audit) {
        return exchange(uri, body, headers, audit, properties.getTimeout(), Duration.ofSeconds(60));
    }

    public JsonNode get(URI uri, List<RequestAudit> audit, Duration requestTimeout, Duration sourceBudget) {
        return exchange(uri, null, Map.of(), audit, requestTimeout, sourceBudget);
    }

    private JsonNode exchange(URI uri, Object body, Map<String, String> headers, List<RequestAudit> audit,
            Duration requestTimeout, Duration sourceBudget) {
        HttpResponse<byte[]> response = exchangeResponse(uri, body, headers, audit, requestTimeout, sourceBudget, "application/json");
        if (response.statusCode() == 204) return json.createObjectNode().put("count", 0).set("results", json.createArrayNode());
        try {
            JsonNode value = json.readTree(new String(response.body(), StandardCharsets.UTF_8));
            if (value == null || value.isNull()) throw new ApiFailure("官方接口未返回有效JSON");
            return value;
        } catch (tools.jackson.core.JacksonException e) {
            throw new ApiFailure("官方接口JSON解析失败");
        }
    }

    /** XML沿用相同的限速、审计、2MB响应上限和可中断请求；解析由来源客户端负责。 */
    public String getXml(URI uri, List<RequestAudit> audit, Duration requestTimeout, Duration sourceBudget) {
        HttpResponse<byte[]> response = exchangeResponse(uri, null, Map.of(), audit, requestTimeout, sourceBudget, "application/xml");
        String xml = new String(response.body(), StandardCharsets.UTF_8);
        if (response.statusCode() == 204 || xml.isBlank()) throw new ApiFailure("官方接口未返回有效XML");
        return xml;
    }

    private HttpResponse<byte[]> exchangeResponse(URI uri, Object body, Map<String, String> headers, List<RequestAudit> audit,
            Duration requestTimeout, Duration sourceBudget, String accept) {
        pace(uri);
        Duration remaining = audit.isEmpty() ? sourceBudget
                : sourceBudget.minus(Duration.between(audit.get(0).requestedAt(), Instant.now()));
        if (remaining.isZero() || remaining.isNegative()) throw new ApiFailure("本来源达到" + sourceBudget.toSeconds() + "秒采集预算，已停止后续请求");
        Duration timeout = requestTimeout.compareTo(remaining) < 0 ? requestTimeout : remaining;
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(timeout)
                .header("Accept", accept).header("User-Agent", "TargetSearch/0.1");
        headers.forEach(request::header);
        if (body == null) request.GET();
        else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        int index = audit.size();
        audit.add(new RequestAudit(body == null ? "GET" : "POST", uri.toString(), body == null ? null : json.valueToTree(body), Instant.now(), null, 0, "未提供"));
        try {
            HttpResponse<byte[]> response = send(request.build(), timeout);
            String release = response.headers().firstValue("x-uniprot-release")
                    .orElse(response.headers().firstValue("x-api-version").orElse("未提供"));
            audit.set(index, new RequestAudit(body == null ? "GET" : "POST", uri.toString(), audit.get(index).requestBody(),
                    audit.get(index).requestedAt(), Instant.now(), response.statusCode(), release));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                boolean retryable = List.of(429, 500, 502, 503, 504).contains(response.statusCode());
                throw new ApiFailure("HTTP " + response.statusCode(), retryable, retryAfter(response));
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiFailure("采集被中断");
        } catch (HttpTimeoutException e) {
            throw new ApiFailure("官方接口请求超时（本次上限" + timeout.toMillis() + "ms）", true, Duration.ZERO);
        } catch (IOException e) {
            throw new ApiFailure("官方接口连接或响应读取失败（" + e.getClass().getSimpleName() + "）", true, Duration.ZERO);
        } finally {
            RequestAudit current = audit.get(index);
            if (current.retrievedAt() == null) audit.set(index, new RequestAudit(current.method(), current.url(),
                    current.requestBody(), current.requestedAt(), Instant.now(), current.httpStatus(), current.release()));
        }
    }

    private Duration retryAfter(HttpResponse<?> response) {
        String value = response.headers().firstValue("Retry-After").orElse("");
        try {
            if (value.matches("[0-9]+")) return Duration.ofSeconds(Long.parseLong(value));
            Duration delay = Duration.between(Instant.now(), java.time.ZonedDateTime.parse(value,
                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (RuntimeException e) { return Duration.ZERO; }
    }

    private HttpResponse<byte[]> send(HttpRequest request, Duration timeout) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request, info -> new LimitedBodySubscriber());
        try { return pending.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) {
            pending.cancel(true);
            throw new HttpTimeoutException("响应体读取超时");
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("官方接口请求失败", e.getCause());
        }
    }

    /** 整个响应体受请求超时和大小上限约束，避免只对响应头设置超时。 */
    static class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return result; }
        public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; subscription.request(1); }
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if ((long) output.size() + buffer.remaining() > 2_000_000) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("单次响应超过2MB采集上限"));
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                output.writeBytes(bytes);
            }
            subscription.request(1);
        }
        public void onError(Throwable error) { result.completeExceptionally(error); }
        public void onComplete() { result.complete(output.toByteArray()); }
    }

    // PubMed、ClinVar与工具补查共享NCBI限速；默认至少1秒，减轻共享出口IP的限流。
    private synchronized void pace(URI uri) {
        String host = uri.getHost();
        long now = System.nanoTime();
        long next = "eutils.ncbi.nlm.nih.gov".equals(host) ? nextNcbi : "www.ebi.ac.uk".equals(host)
                && uri.getPath().contains("/gwas/") ? nextGwas : now;
        if (next > now) {
            try { java.util.concurrent.TimeUnit.NANOSECONDS.sleep(next - now); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new ApiFailure("采集被中断"); }
        }
        if ("eutils.ncbi.nlm.nih.gov".equals(host)) nextNcbi = System.nanoTime() + properties.getNcbiMinInterval().toNanos();
        if ("www.ebi.ac.uk".equals(host) && uri.getPath().contains("/gwas/")) nextGwas = System.nanoTime() + 700_000_000L;
    }

    public static class ApiFailure extends RuntimeException {
        private final boolean retryable;
        private final Duration retryAfter;
        public ApiFailure(String message) { this(message, false, Duration.ZERO); }
        public ApiFailure(String message, boolean retryable, Duration retryAfter) {
            super(message); this.retryable = retryable; this.retryAfter = retryAfter;
        }
        public boolean retryable() { return retryable; }
        public Duration retryAfter() { return retryAfter; }
    }
}
