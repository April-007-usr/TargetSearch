package com.targetsearch.client;

import com.targetsearch.model.collection.CollectionResult.*;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver;
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleRequestProducer;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.http.*;
import org.apache.hc.core5.http.nio.entity.AbstractBinAsyncEntityConsumer;
import org.apache.hc.core5.http.nio.support.BasicResponseConsumer;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/**
 * 自有静态网页读取器。只发GET，不携带登录信息；模型来源授权仍由工具会话负责。
 * 每跳独立验证URL，DNS校验直接置于建立连接时使用的解析器中，避免“检查后再次解析”绕过。
 * 同步入口由sourceExecutor调用，底层使用有界异步连接池，等待可取消且受整个调用预算约束。
 */
@Component
public class WebFetchClient implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(WebFetchClient.class);
    private final boolean enabled;
    private final Duration timeout;
    private final int maxBytes, maxRedirects;
    private final CloseableHttpAsyncClient http;

    @Autowired
    public WebFetchClient(@Value("${research.web-fetch.enabled:true}") boolean enabled,
            @Value("${research.web-fetch.timeout:PT20S}") Duration timeout,
            @Value("${research.web-fetch.max-response-bytes:2000000}") int maxBytes,
            @Value("${research.web-fetch.max-redirects:3}") int maxRedirects) {
        this(enabled, timeout, maxBytes, maxRedirects, new PublicDnsResolver());
    }

    /** 仅供同包本地HTTP测试注入解析器，生产配置不提供关闭公网地址校验的开关。 */
    WebFetchClient(boolean enabled, Duration timeout, int maxBytes, int maxRedirects, DnsResolver resolver) {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(60)) > 0
                || maxBytes < 1024 || maxBytes > 2_000_000 || maxRedirects < 0 || maxRedirects > 5)
            throw new IllegalArgumentException("网页配置无效：超时大于0且不超过60秒，响应上限1024至2000000字节，重定向0至5次");
        this.enabled = enabled; this.timeout = timeout; this.maxBytes = maxBytes; this.maxRedirects = maxRedirects;
        var manager = PoolingAsyncClientConnectionManagerBuilder.create().setDnsResolver(Objects.requireNonNull(resolver))
                .setMaxConnTotal(8).setMaxConnPerRoute(2).setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(Math.min(timeout.toMillis(), 5000))).build()).build();
        http = HttpAsyncClients.custom().setConnectionManager(manager).setRoutePlanner(new DefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE))
                .setIOReactorConfig(IOReactorConfig.custom().setIoThreadCount(2).build())
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofMilliseconds(timeout.toMillis()))
                        .setResponseTimeout(Timeout.ofMilliseconds(timeout.toMillis())).setHardCancellationEnabled(true).build())
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement().disableAuthCaching().disableContentCompression().build();
        http.start();
    }

    public boolean configured() { return enabled; }
    public SourceResult fetch(String url, int maxCharacters) { return fetch(url, maxCharacters, () -> false); }

    public SourceResult fetch(String url, int maxCharacters, BooleanSupplier cancelled) {
        Objects.requireNonNull(cancelled);
        long start = System.nanoTime(), deadline = start + timeout.toNanos();
        SourceBuffer b = new SourceBuffer("web-fetch");
        b.metadata.put("provider", "local HTTP + jsoup").put("operation", "fetch-public-page")
                .put("totalMeaning", "returnedPages").put("javascriptExecuted", false).put("maxResponseBytes", maxBytes).put("maxRedirects", maxRedirects);
        String status = "FAILED", reason = "UNEXPECTED_ERROR";
        log.info("网页读取开始 thread={}", Thread.currentThread().getName());
        try {
            check(cancelled, deadline);
            if (!enabled) { status = "NOT_CONFIGURED"; b.status = SourceStatus.NOT_CONFIGURED; reason = "NOT_CONFIGURED"; b.limitations.add("本地网页读取未启用，未执行HTTP请求"); return b.result(); }
            require(maxCharacters >= 1000 && maxCharacters <= 12000, "INVALID_ARGUMENT", "网页返回字符数须为1000至12000");
            URI initial = checkedUri(url), current = initial;
            Set<URI> visited = new HashSet<>();
            for (int hop = 0; ; hop++) {
                check(cancelled, deadline);
                require(visited.add(current), "REDIRECT_LOOP", "网页重定向出现循环");
                Message<HttpResponse, byte[]> response = request(current, b, cancelled, deadline);
                int code = response.getHead().getCode();
                if (Set.of(301, 302, 303, 307, 308).contains(code)) {
                    require(hop < maxRedirects, "REDIRECT_LIMIT", "网页重定向达到上限");
                    String location = header(response.getHead(), "Location");
                    require(!location.isBlank(), "INVALID_REDIRECT", "网页重定向未提供有效Location");
                    URI next;
                    try { next = checkedUri(current.resolve(location).toString()); }
                    catch (IllegalArgumentException error) { throw new FetchFailure("UNSAFE_REDIRECT", "网页重定向目标未通过公开URL校验"); }
                    require(!current.getScheme().equals("https") || next.getScheme().equals("https"), "UNSAFE_REDIRECT", "拒绝HTTPS降级到HTTP的重定向");
                    current = next; continue;
                }
                require(code >= 200 && code < 300 && code != 204, "HTTP_ERROR", "网页HTTP " + code + "，未取得有效页面");
                String typeHeader = header(response.getHead(), "Content-Type");
                require(!typeHeader.isBlank(), "UNSUPPORTED_CONTENT_TYPE", "网页未声明Content-Type，未猜测响应格式");
                ContentType type;
                try { type = ContentType.parse(typeHeader); }
                catch (RuntimeException error) { throw new FetchFailure("UNSUPPORTED_CHARSET", "网页Content-Type或字符集无效"); }
                String mime = type.getMimeType().toLowerCase(Locale.ROOT);
                require(Set.of("text/html", "application/xhtml+xml", "text/plain").contains(mime), "UNSUPPORTED_CONTENT_TYPE", "本版仅支持HTML/XHTML和纯文本，不处理PDF、JSON或二进制文件");
                byte[] bytes = decode(response.getBody() == null ? new byte[0] : response.getBody(), header(response.getHead(), "Content-Encoding"), cancelled, deadline);
                require(bytes.length > 0, "EMPTY_CONTENT", "网页响应体为空");
                String title = "", text;
                if (mime.equals("text/plain")) text = new String(bytes, type.getCharset() == null ? StandardCharsets.UTF_8 : type.getCharset()).strip();
                else {
                    var document = Jsoup.parse(new ByteArrayInputStream(bytes), type.getCharset() == null ? null : type.getCharset().name(), current.toString());
                    title = document.title().strip();
                    document.select("script,style,noscript,nav,form,button,[hidden],[aria-hidden=true]").remove();
                    Element main = document.selectFirst("main,[role=main]");
                    if (main == null) main = document.selectFirst("article");
                    if (main == null) main = document.body();
                    if (main != null) {
                        main.select("td,th").forEach(cell -> cell.appendText("\t"));
                        main.select("p,div,section,article,h1,h2,h3,h4,h5,h6,li,tr,blockquote").forEach(block -> block.appendText("\n"));
                    }
                    text = main == null ? "" : main.wholeText().replaceAll("[\\t\\x0B\\f\\r ]+", " ").replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").strip();
                }
                check(cancelled, deadline);
                require(!text.isBlank(), "EMPTY_CONTENT", "页面未提取到可读静态正文；可能需要JavaScript或登录");
                String lower = text.toLowerCase(Locale.ROOT);
                require(text.length() >= 300 || !lower.matches("(?s).*(?:enable javascript|javascript is required|just a moment|checking your browser|verify you are human|captcha|请启用javascript|正在验证|验证码).*"),
                        "DYNAMIC_OR_BLOCKED", "页面返回动态渲染提示或访问验证内容，未当作正文");
                int end = Math.min(text.length(), maxCharacters);
                if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                boolean truncated = end < text.length();
                var row = b.metadata.objectNode().put("requestedUrl", initial.toString()).put("finalUrl", current.toString()).put("title", title.substring(0, Math.min(title.length(), 500)))
                        .put("titleTruncated", title.length() > 500)
                        .put("contentType", mime).put("retrievedAt", Instant.now().toString()).put("text", text.substring(0, end))
                        .put("fullText", text).put("textTruncated", truncated).put("extractedCharacters", text.length()).put("providedCharacters", end);
                row.putObject("_links").putObject("self").put("href", current.toString());
                b.records.add(row); b.total = 1; b.complete = true;
                b.metadata.put("requestedCharacters", maxCharacters).put("responseBytes", response.getBody() == null ? 0 : response.getBody().length)
                        .put("decodedBytes", bytes.length).put("redirects", hop).put("storedFullText", true);
                b.limitations.add("仅提取静态HTTP响应中的可读文本，不执行JavaScript，不登录，不将访问成功当作科学事实已核验或完整论文已取得。");
                if (truncated) b.limitations.add("text字段达到字符上限；完整已提取静态文本保存在fullText，模型侧只提供text及截断标记。");
                status = "SUCCESS"; reason = "NONE"; return b.result();
            }
        } catch (CancellationException error) { status = "CANCELLED"; reason = "CANCELLED"; throw error;
        } catch (FetchFailure error) {
            reason = error.reason; b.status = SourceStatus.FAILED; b.limitations.add(error.getMessage());
        } catch (IllegalArgumentException error) {
            reason = "INVALID_ARGUMENT"; b.status = SourceStatus.FAILED; b.limitations.add("网页URL或参数无效，未执行不安全的请求");
        } catch (Exception error) {
            checkCancelled(cancelled); reason = "EXECUTION_FAILED"; b.status = SourceStatus.FAILED;
            b.limitations.add("网页连接、解压或正文解析失败（" + error.getClass().getSimpleName() + "），未自动重试");
        } finally {
            b.metadata.put("failureReason", reason);
            log.info("网页读取结束 status={} reason={} requests={} records={} elapsedMs={} thread={}", status, reason, b.requests.size(), b.records.size(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), Thread.currentThread().getName());
        }
        return b.result();
    }

    private Message<HttpResponse, byte[]> request(URI uri, SourceBuffer b, BooleanSupplier cancelled, long deadline) throws InterruptedException {
        SimpleHttpRequest request = new SimpleHttpRequest("GET", uri);
        request.setHeader("Accept", "text/html,application/xhtml+xml,text/plain"); request.setHeader("Accept-Encoding", "gzip, deflate");
        request.setHeader("User-Agent", "TargetSearch/0.1 (public evidence reader)");
        int index = b.requests.size(); Instant started = Instant.now();
        b.requests.add(new RequestAudit("GET", uri.toString(), null, started, null, 0, "HTTP"));
        AtomicInteger observedStatus = new AtomicInteger();
        var consumer = new BasicResponseConsumer<byte[]>(new LimitedConsumer(maxBytes)) {
            @Override public void consumeResponse(HttpResponse head, EntityDetails entity, HttpContext context,
                    FutureCallback<Message<HttpResponse, byte[]>> callback) throws HttpException, IOException {
                observedStatus.set(head.getCode()); super.consumeResponse(head, entity, context, callback);
            }
        };
        Future<Message<HttpResponse, byte[]>> pending = null;
        try {
            pending = http.execute(SimpleRequestProducer.create(request), consumer, null);
            while (true) {
                check(cancelled, deadline);
                try {
                    Message<HttpResponse, byte[]> result = pending.get(Math.min(deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                    b.requests.set(index, new RequestAudit("GET", uri.toString(), null, started, Instant.now(), result.getHead().getCode(), "HTTP"));
                    return result;
                } catch (TimeoutException ignored) { }
                catch (ExecutionException error) {
                    for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
                        if (cause instanceof FetchFailure failure) throw failure;
                        if (cause instanceof BlockedAddress) throw new FetchFailure("UNSAFE_ADDRESS", "目标DNS解析包含本机、内网或非公网地址，连接已拒绝");
                        if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException)
                            throw new FetchFailure("TIMEOUT", "网页连接或响应超过等待预算");
                    }
                    throw new FetchFailure("CONNECTION_FAILED", "网页连接或响应读取失败，未自动重试");
                }
            }
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new CancellationException("网页读取线程被中断");
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
            RequestAudit audit = b.requests.get(index);
            if (audit.retrievedAt() == null) b.requests.set(index, new RequestAudit("GET", uri.toString(), null, started, Instant.now(), observedStatus.get(), "HTTP"));
        }
    }

    private byte[] decode(byte[] body, String encoding, BooleanSupplier cancelled, long deadline) throws IOException {
        if (encoding.isBlank() || encoding.equalsIgnoreCase("identity")) return body;
        InputStream stream = switch (encoding.toLowerCase(Locale.ROOT).strip()) {
            case "gzip" -> new GZIPInputStream(new ByteArrayInputStream(body));
            case "deflate" -> new InflaterInputStream(new ByteArrayInputStream(body));
            default -> throw new FetchFailure("UNSUPPORTED_ENCODING", "页面压缩格式暂不支持");
        };
        try (stream; var output = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192]; int read;
            while ((read = stream.read(chunk)) != -1) {
                check(cancelled, deadline); require(output.size() + (long) read <= maxBytes, "RESPONSE_TOO_LARGE", "网页解压后超过响应大小上限");
                output.write(chunk, 0, read);
            }
            return output.toByteArray();
        }
    }

    static URI checkedUri(String value) {
        if (value == null || value.length() > 2000 || value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
        URI uri = URI.create(value); String host = uri.getHost();
        if (!uri.isAbsolute() || host == null || uri.getUserInfo() != null || !Set.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT)) || uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException();
        String lower = host.toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        if (!lower.matches("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{1,62}")
                || lower.endsWith(".localhost") || lower.endsWith(".local") || lower.endsWith(".internal") || lower.endsWith(".lan")) throw new IllegalArgumentException();
        if (uri.getRawQuery() != null) for (String field : uri.getRawQuery().split("&")) {
            String key = URLDecoder.decode(field.split("=", 2)[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (Set.of("key", "apikey", "api_key", "token", "access_token", "password", "authorization").contains(key)) throw new IllegalArgumentException();
        }
        // fragment不参与HTTP请求和审计，移除后再判断重定向循环。
        String normalized = uri.getScheme().toLowerCase(Locale.ROOT) + uri.toString().substring(uri.getScheme().length());
        if (uri.getRawFragment() != null) normalized = normalized.substring(0, normalized.indexOf('#'));
        return URI.create(normalized).normalize();
    }

    static void verifyPublicAddress(InetAddress address) throws BlockedAddress {
        if (address == null || address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) throw new BlockedAddress();
        byte[] a = address.getAddress();
        if (a.length == 4) {
            int x = a[0] & 255, y = a[1] & 255, z = a[2] & 255;
            if (x == 0 || x == 10 || x == 127 || x >= 224 || x == 100 && y >= 64 && y <= 127 || x == 169 && y == 254
                    || x == 172 && y >= 16 && y <= 31 || x == 192 && (y == 168 || y == 0 && (z == 0 || z == 2) || y == 88 && z == 99)
                    || x == 198 && (y == 18 || y == 19 || y == 51 && z == 100) || x == 203 && y == 0 && z == 113) throw new BlockedAddress();
        } else if (a.length != 16 || (a[0] & 0xe0) != 0x20 || a[0] == 0x20 && a[1] == 1 && ((a[2] & 0xfe) == 0 || (a[2] & 255) == 13 && (a[3] & 255) == 184)
                || a[0] == 0x20 && a[1] == 2 || (a[0] & 255) == 63 && (a[1] & 255) == 255 && (a[2] & 0xf0) == 0) throw new BlockedAddress();
        try { if (NetworkInterface.getByInetAddress(address) != null) throw new BlockedAddress(); }
        catch (SocketException error) { throw new BlockedAddress(); }
    }

    static final class PublicDnsResolver implements DnsResolver {
        private final DnsResolver delegate;
        PublicDnsResolver() { this(SystemDefaultDnsResolver.INSTANCE); }
        PublicDnsResolver(DnsResolver delegate) { this.delegate = delegate; }
        public InetAddress[] resolve(String host) throws UnknownHostException {
            InetAddress[] addresses = delegate.resolve(host);
            if (addresses.length == 0) throw new BlockedAddress();
            for (InetAddress address : addresses) verifyPublicAddress(address);
            return addresses;
        }
        public String resolveCanonicalHostname(String host) { return host; }
    }

    private static class LimitedConsumer extends AbstractBinAsyncEntityConsumer<byte[]> {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream(); private final int limit;
        LimitedConsumer(int limit) { this.limit = limit; }
        protected void streamStart(ContentType contentType) { }
        protected int capacityIncrement() { return 8192; }
        protected void data(ByteBuffer buffer, boolean endOfStream) throws IOException {
            if (output.size() + (long) buffer.remaining() > limit)
                throw new IOException("Response size limit exceeded", new FetchFailure("RESPONSE_TOO_LARGE", "网页响应超过大小上限"));
            byte[] bytes = new byte[buffer.remaining()]; buffer.get(bytes); output.writeBytes(bytes);
        }
        protected byte[] generateContent() { return output.toByteArray(); }
        public void releaseResources() { output.reset(); }
    }
    private static String header(HttpResponse response, String name) { Header header = response.getFirstHeader(name); return header == null ? "" : header.getValue(); }
    private static void check(BooleanSupplier cancelled, long deadline) { checkCancelled(cancelled); if (System.nanoTime() >= deadline) throw new FetchFailure("TIMEOUT", "网页读取超过总等待预算"); }
    private static void checkCancelled(BooleanSupplier cancelled) { if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("网页读取已取消"); }
    private static void require(boolean condition, String reason, String message) { if (!condition) throw new FetchFailure(reason, message); }
    static final class BlockedAddress extends UnknownHostException { BlockedAddress() { super("Target address is not public"); } }
    private static final class FetchFailure extends RuntimeException { final String reason; FetchFailure(String reason, String message) { super(message); this.reason = reason; } }
    @Override @PreDestroy public void close() { http.close(CloseMode.IMMEDIATE); }
}
