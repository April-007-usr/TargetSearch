package com.targetsearch.client;

import com.sun.net.httpserver.*;
import com.targetsearch.model.collection.CollectionResult.*;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;

class WebFetchClientTest {
    private HttpServer server;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final List<WebFetchClient> clients = new ArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final AtomicInteger dnsCalls = new AtomicInteger();
    private volatile CountDownLatch bodyEntered = new CountDownLatch(1);

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.setExecutor(workers); server.createContext("/", this::reply); server.start();
    }
    @AfterEach void close() throws Exception { clients.forEach(WebFetchClient::close); server.stop(0); workers.shutdownNow(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)); }
    private String url(String path) { return "http://fixture.example:" + server.getAddress().getPort() + path; }
    private DnsResolver resolver() { return new DnsResolver() {
        public InetAddress[] resolve(String host) throws UnknownHostException { dnsCalls.incrementAndGet(); return new InetAddress[]{InetAddress.getByAddress(new byte[]{127,0,0,1})}; }
        public String resolveCanonicalHostname(String host) { return host; }
    }; }
    private WebFetchClient client() { return client(Duration.ofSeconds(2), 2000000, 3); }
    private WebFetchClient client(Duration timeout, int bytes, int redirects) { WebFetchClient result = new WebFetchClient(true, timeout, bytes, redirects, resolver()); clients.add(result); return result; }

    @Test void extractsStaticMainContentTitleEntitiesAndTableSeparatorsWithoutFollowingEmbeddedResources() {
        SourceResult result = client().fetch(url("/html"), 8000);
        assertEquals(SourceStatus.SUCCESS, result.status(), result.limitations().toString()); assertTrue(result.complete());
        var row = result.records().get(0);
        assertEquals("Evidence & biology", row.path("title").asText());
        assertTrue(row.path("text").asText().contains("Measured effect & result"));
        assertTrue(row.path("text").asText().contains("100 nM"));
        assertFalse(row.path("text").asText().contains("private-script")); assertFalse(row.path("text").asText().contains("Navigation"));
        assertEquals(url("/html"), row.path("finalUrl").asText()); assertEquals(1, paths.size()); assertEquals(1, dnsCalls.get());
        assertEquals(200, result.requests().get(0).httpStatus()); assertNotNull(result.requests().get(0).retrievedAt());
    }

    @Test void followsRelativeRedirectsWithAnAuditForEveryHopAndNoCookieOrAuthorizationForwarding() {
        SourceResult result = client().fetch(url("/redirect"), 8000);
        assertTrue(result.complete(), result.limitations().toString());
        assertEquals(List.of("/redirect", "/redirect2", "/html"), paths);
        assertEquals(List.of(302, 307, 200), result.requests().stream().map(RequestAudit::httpStatus).toList());
        assertEquals(2, result.metadata().path("redirects").asInt()); assertEquals(url("/html"), result.records().get(0).path("_links").path("self").path("href").asText());
    }

    @Test void truncatesOnlyTheModelTextWhileRetainingFullExtractedTextAndExplicitCounts() {
        SourceResult result = client().fetch(url("/long"), 1000);
        assertTrue(result.complete()); var row = result.records().get(0);
        assertTrue(row.path("textTruncated").asBoolean()); assertEquals(1000, row.path("text").asText().length());
        assertEquals(5000, row.path("fullText").asText().length()); assertEquals(5000, row.path("extractedCharacters").asInt());
    }

    @ParameterizedTest @ValueSource(strings = {"/gbk", "/gbk-meta"})
    void decodesDeclaredHttpCharsetAndHtmlMetaCharset(String path) {
        SourceResult result = client().fetch(url(path), 8000); assertTrue(result.complete(), result.limitations().toString());
        assertTrue(result.records().get(0).path("text").asText().contains("组织分布"));
    }

    @ParameterizedTest @ValueSource(strings = {"/gzip", "/deflate"})
    void readsCompressedResponsesUnderIndependentEncodedAndDecodedSizeLimits(String path) {
        SourceResult result = client().fetch(url(path), 8000); assertTrue(result.complete(), result.limitations().toString());
        assertTrue(result.records().get(0).path("text").asText().contains("Actual compressed evidence"));
    }

    @Test void rejectsRawAndDecompressedOversizeBodiesAndKeepsTheClientUsableAfterwards() {
        WebFetchClient client = client(Duration.ofSeconds(2), 1024, 3);
        for (String path : List.of("/oversize", "/gzip-bomb")) {
            SourceResult failed = client.fetch(url(path), 1000);
            assertEquals(SourceStatus.FAILED, failed.status()); assertEquals("RESPONSE_TOO_LARGE", failed.metadata().path("failureReason").asText());
            assertTrue(failed.records().isEmpty()); assertNotNull(failed.requests().get(0).retrievedAt()); assertEquals(200, failed.requests().get(0).httpStatus());
        }
        assertTrue(client.fetch(url("/text"), 1000).complete());
    }

    @ParameterizedTest @ValueSource(strings = {"/pdf", "/json", "/no-type", "/empty", "/dynamic", "/captcha"})
    void unsupportedOrUnavailableContentIsNotReportedAsUsefulPageOrNoHits(String path) {
        SourceResult result = client().fetch(url(path), 1000);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete()); assertTrue(result.records().isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"/http401", "/http403", "/http429", "/http500"})
    void preservesHttpFailureAuditsWithoutEchoingProviderErrorBodiesOrRetrying(String path) {
        SourceResult result = client().fetch(url(path), 1000);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(Integer.parseInt(path.substring(5)), result.requests().get(0).httpStatus());
        assertFalse(result.toString().contains("private-provider-error")); assertEquals(1, paths.size());
    }

    @Test void rejectsUnsafeRedirectsBeforeContactingTheNextHostAndStopsLoopsOrTooManyHops() {
        for (String path : List.of("/unsafe-redirect", "/loop")) {
            SourceResult result = client().fetch(url(path), 1000);
            assertEquals(SourceStatus.FAILED, result.status()); assertEquals(1, result.requests().size());
        }
        SourceResult limited = client(Duration.ofSeconds(2), 2000000, 1).fetch(url("/redirect"), 1000);
        assertEquals("REDIRECT_LIMIT", limited.metadata().path("failureReason").asText()); assertEquals(2, limited.requests().size());
    }

    @Test void rejectsInvalidPrivateOrCredentialUrlsBeforeHttpAndNormalizesSchemeAndFragments() {
        WebFetchClient client = client();
        for (String value : Arrays.asList(null, "", "file:///secret", "http://localhost/x", "http://127.1/x", "http://2130706433/x", "http://[::1]/x",
                "https://user:secret@example.org/", "https://example.org/?api%5Fkey=private", "https://example.org/?TOKEN=private", "http://example.org:0/", "http://example.org:99999/")) {
            SourceResult result = client.fetch(value, 1000); assertEquals(SourceStatus.FAILED, result.status()); assertTrue(result.requests().isEmpty());
        }
        assertEquals("https://example.org/one", WebFetchClient.checkedUri("HTTPS://example.org/one#anchor").toString());
        assertEquals(0, dnsCalls.get()); assertTrue(paths.isEmpty());
    }

    @Test void validatesAllDnsResultsInTheConnectionResolverAndRejectsMixedPublicPrivateAnswers() throws Exception {
        DnsResolver mixed = new DnsResolver() {
            public InetAddress[] resolve(String host) throws UnknownHostException { return new InetAddress[]{InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")}; }
            public String resolveCanonicalHostname(String host) { return host; }
        };
        WebFetchClient client = new WebFetchClient(true, Duration.ofSeconds(2), 2000000, 3, new WebFetchClient.PublicDnsResolver(mixed)); clients.add(client);
        SourceResult result = client.fetch(url("/html"), 1000);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals("UNSAFE_ADDRESS", result.metadata().path("failureReason").asText());
        assertTrue(paths.isEmpty()); assertNotNull(result.requests().get(0).retrievedAt());
    }

    @Test void blocksNonGlobalAddressesIncludingMappedIpv4AndAllowsPublicDnsAnswers() throws Exception {
        for (String ip : List.of("0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.169.254", "172.16.0.1", "192.168.0.1", "192.0.2.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1", "255.255.255.255", "::1", "::ffff:127.0.0.1", "fe80::1", "fc00::1", "2001:db8::1", "2002:7f00:1::1"))
            assertThrows(WebFetchClient.BlockedAddress.class, () -> WebFetchClient.verifyPublicAddress(InetAddress.getByName(ip)), ip);
        assertDoesNotThrow(() -> WebFetchClient.verifyPublicAddress(InetAddress.getByName("8.8.8.8")));
        assertDoesNotThrow(() -> WebFetchClient.verifyPublicAddress(InetAddress.getByName("2606:4700:4700::1111")));
    }

    @Test void responseHeaderAndBodyWaitingShareOneTotalDeadline() {
        WebFetchClient client = client(Duration.ofMillis(150), 2000000, 3);
        for (String path : List.of("/slow-header", "/slow-body")) {
            SourceResult result = client.fetch(url(path), 1000);
            assertEquals(SourceStatus.FAILED, result.status()); assertEquals("TIMEOUT", result.metadata().path("failureReason").asText());
            assertNotNull(result.requests().get(0).retrievedAt());
        }
    }

    @Test void cancellationStopsBeforeHttpAndCancelsAnInFlightResponseBody() throws Exception {
        WebFetchClient client = client();
        assertThrows(CancellationException.class, () -> client.fetch(url("/text"), 1000, () -> true)); assertTrue(paths.isEmpty());
        AtomicBoolean cancelled = new AtomicBoolean(); ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<SourceResult> result = caller.submit(() -> client.fetch(url("/slow-body"), 1000, cancelled::get));
            assertTrue(bodyEntered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
            assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS)).getCause());
        } finally { caller.shutdownNow(); assertTrue(caller.awaitTermination(2, TimeUnit.SECONDS)); }
    }

    @Test void disabledAndClosedClientsReturnExplicitStatesWithoutHanging() {
        WebFetchClient disabled = new WebFetchClient(false, Duration.ofSeconds(1), 2000000, 3, resolver()); clients.add(disabled);
        assertEquals(SourceStatus.NOT_CONFIGURED, disabled.fetch(url("/text"), 1000).status()); assertTrue(paths.isEmpty());
        WebFetchClient closed = client(); closed.close();
        SourceResult result = closed.fetch(url("/text"), 1000);
        assertEquals(SourceStatus.FAILED, result.status()); assertNotNull(result.requests().get(0).retrievedAt());
    }

    private void reply(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath(); paths.add(path);
        assertNull(exchange.getRequestHeaders().getFirst("Authorization")); assertNull(exchange.getRequestHeaders().getFirst("Cookie"));
        assertEquals("GET", exchange.getRequestMethod());
        if (path.equals("/redirect") || path.equals("/redirect2") || path.equals("/unsafe-redirect") || path.equals("/loop")) {
            exchange.getResponseHeaders().set("Location", path.equals("/redirect") ? "/redirect2" : path.equals("/redirect2") ? "/html" : path.equals("/loop") ? "/loop#other" : "http://127.0.0.1/private");
            exchange.getResponseHeaders().set("Set-Cookie", "private-cookie=secret"); exchange.sendResponseHeaders(path.equals("/redirect2") ? 307 : 302, -1); exchange.close(); return;
        }
        if (path.equals("/slow-header")) try { Thread.sleep(500); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        String text = switch (path) {
            case "/html" -> "<html><head><title>Evidence &amp; biology</title></head><body><nav>Navigation</nav><script>private-script</script><main><h1>Actual title</h1><p>Measured effect &amp; result</p><table><tr><td>100</td><td>nM</td></tr></table><div hidden>Hidden</div><img src='/not-fetched'/></main></body></html>";
            case "/long" -> "A".repeat(5000);
            case "/oversize", "/gzip-bomb" -> "A".repeat(4000);
            case "/gbk" -> "组织分布的实际证据";
            case "/gbk-meta" -> "<html><head><meta charset='GB18030'></head><body>组织分布的实际证据</body></html>";
            case "/gzip", "/deflate" -> "Actual compressed evidence";
            case "/dynamic" -> "<html><body>Please enable JavaScript to continue</body></html>";
            case "/captcha" -> "Verify you are human";
            case "/empty" -> "";
            default -> path.startsWith("/http") ? "private-provider-error" : "Actual plain text evidence";
        };
        String contentType = switch (path) {
            case "/html", "/dynamic", "/gbk-meta" -> "text/html";
            case "/gbk" -> "text/plain; charset=GB18030";
            case "/pdf" -> "application/pdf";
            case "/json" -> "application/json";
            default -> "text/plain; charset=UTF-8";
        };
        if (!path.equals("/no-type")) exchange.getResponseHeaders().set("Content-Type", contentType);
        byte[] bytes = text.getBytes(path.startsWith("/gbk") ? Charset.forName("GB18030") : StandardCharsets.UTF_8);
        if (path.startsWith("/gzip") || path.equals("/deflate")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (OutputStream compressor = path.equals("/deflate") ? new DeflaterOutputStream(output) : new GZIPOutputStream(output)) { compressor.write(bytes); }
            bytes = output.toByteArray(); exchange.getResponseHeaders().set("Content-Encoding", path.equals("/deflate") ? "deflate" : "gzip");
        }
        try {
            exchange.sendResponseHeaders(path.startsWith("/http") ? Integer.parseInt(path.substring(5)) : 200, bytes.length == 0 ? -1 : bytes.length);
            try (var stream = exchange.getResponseBody()) {
                if (path.equals("/slow-body")) { stream.write(bytes, 0, 1); stream.flush(); bodyEntered.countDown(); try { Thread.sleep(1000); } catch (InterruptedException error) { Thread.currentThread().interrupt(); } stream.write(bytes, 1, bytes.length - 1); }
                else stream.write(bytes);
            }
        } catch (IOException ignored) { exchange.close(); }
    }
}
