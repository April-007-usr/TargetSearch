package com.targetsearch.client;

import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** StepSearch的Streamable HTTP MCP适配；运行时先协商协议、读取tools/list，再映射实际参数Schema。 */
@Component
public class StepSearchClient {
    private final URI endpoint;
    private final String apiKey;
    private final boolean enabled;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonMapper json = JsonMapper.builder().build();

    public StepSearchClient(@Value("${research.step-search.endpoint:https://api.stepfun.com/step_plan/v1/mcp/web_search/mcp}") String endpoint,
            @Value("${research.step-search.api-key:}") String apiKey,
            @Value("${research.step-search.enabled:true}") boolean enabled,
            @Value("${research.step-search.timeout:PT20S}") Duration timeout) {
        this.endpoint = URI.create(endpoint); this.apiKey = apiKey; this.enabled = enabled; this.timeout = timeout;
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("StepSearch超时须大于0且不超过60秒");
        if (this.endpoint.getHost() == null || this.endpoint.getUserInfo() != null || this.endpoint.getQuery() != null
                || this.endpoint.getFragment() != null || !Set.of("http", "https").contains(this.endpoint.getScheme()))
            throw new IllegalArgumentException("StepSearch端点须为无凭据的HTTP(S)地址");
        if (!"https".equals(this.endpoint.getScheme()) && !Set.of("localhost", "127.0.0.1", "[::1]").contains(this.endpoint.getHost()))
            throw new IllegalArgumentException("远程StepSearch端点须使用HTTPS");
    }

    public boolean configured() { return enabled && apiKey != null && !apiKey.isBlank(); }
    public SourceResult search(String query, int maxResults, BooleanSupplier cancelled) {
        if (query == null || query.isBlank() || query.length() > 600 || maxResults < 1 || maxResults > 10)
            throw new IllegalArgumentException("StepSearch查询或数量无效");
        return call("web_search", query, maxResults, cancelled);
    }
    /** URL来源授权由任务工具会话先校验，本类不直接访问网页，交给已配置MCP服务读取。 */
    public SourceResult fetch(String url, int maxCharacters, BooleanSupplier cancelled) {
        if (!publicUrl(url) || maxCharacters < 1000 || maxCharacters > 12000) throw new IllegalArgumentException("StepSearch读取参数无效");
        return call("web_fetch", url, maxCharacters, cancelled);
    }

    private SourceResult call(String tool, String input, int limit, BooleanSupplier cancelled) {
        Objects.requireNonNull(cancelled);
        checkCancelled(cancelled);
        SourceBuffer b = new SourceBuffer("step-search");
        b.metadata.put("provider", "StepSearch MCP").put("remoteTool", tool).put("totalMeaning", "returnedMcpPayloads")
                .put("contentKind", tool.equals("web_search") ? "search_results_not_full_text" : "page_content");
        if (!configured()) {
            b.status = SourceStatus.NOT_CONFIGURED;
            b.limitations.add("StepSearch未启用或未配置独立API密钥，未执行联网请求"); return b.result();
        }
        Connection connection = new Connection(b, cancelled);
        try {
            JsonNode init = connection.rpc("initialize", json.createObjectNode().put("protocolVersion", "2025-03-26")
                    .set("capabilities", json.createObjectNode()), true);
            String protocol = init.path("protocolVersion").asText();
            b.require(Set.of("2025-03-26", "2025-06-18", "2025-11-25").contains(protocol), "StepSearch协商了暂不支持的MCP协议版本");
            connection.protocol = protocol;
            connection.rpc("notifications/initialized", json.createObjectNode(), false);
            JsonNode definition = null;
            String cursor = null;
            for (int page = 0; page < 3 && definition == null; page++) {
                ObjectNode params = json.createObjectNode(); if (cursor != null) params.put("cursor", cursor);
                JsonNode listed = connection.rpc("tools/list", params, true);
                b.require(listed.path("tools").isArray(), "StepSearch未返回有效工具目录");
                for (JsonNode item : listed.path("tools")) if (item.path("name").asText().equals(tool)) definition = item;
                cursor = listed.path("nextCursor").asText(null);
                if (cursor == null || cursor.isBlank()) break;
            }
            b.require(definition != null, "StepSearch实际工具目录未提供所需工具");
            JsonNode schema = definition.path("inputSchema");
            b.require(schema.path("properties").isObject(), "StepSearch工具参数Schema不受支持");
            ObjectNode arguments = json.createObjectNode();
            String field = findField(schema, tool.equals("web_search") ? List.of("query", "q", "search_query", "queries") : List.of("url", "urls"));
            b.require(field != null, "StepSearch实际Schema中未找到可映射的查询或URL参数");
            JsonNode property = schema.path("properties").path(field);
            if (property.path("type").asText().equals("string")) arguments.put(field, input);
            else if (property.path("type").asText().equals("array") && property.path("items").path("type").asText().equals("string")) arguments.putArray(field).add(input);
            else throw new OfficialApiHttpClient.ApiFailure("StepSearch查询/URL参数类型暂不支持");
            String limitField = findField(schema, tool.equals("web_search")
                    ? List.of("n", "max_results", "maxResults", "num_results", "count", "num") : List.of("max_chars", "maxCharacters"));
            if (limitField != null) {
                JsonNode bounds = schema.path("properties").path(limitField);
                b.require(bounds.path("type").asText().equals("integer"), "StepSearch数量参数不是整数");
                b.require(!bounds.has("minimum") || limit >= bounds.path("minimum").asInt(), "请求数量低于远端Schema下限");
                b.require(!bounds.has("maximum") || limit <= bounds.path("maximum").asInt(), "请求数量高于远端Schema上限");
                arguments.put(limitField, limit);
            } else b.limitations.add("远端工具未声明对应数量/字符上限参数；请求未携带该参数，本地响应仍受大小和模型输入上限约束。");
            if (tool.equals("web_search") && schema.path("properties").path("category").path("enum").valueStream()
                    .anyMatch(value -> value.asText().equals("research"))) arguments.put("category", "research");
            for (JsonNode required : schema.path("required")) {
                String name = required.asText();
                if (!arguments.has(name)) {
                    JsonNode fallback = schema.path("properties").path(name).get("default");
                    b.require(fallback != null, "StepSearch实际Schema包含尚未支持的必填参数");
                    arguments.set(name, fallback.deepCopy());
                }
            }
            b.metadata.set("remoteInputSchema", schema.deepCopy());
            b.metadata.put("remoteLimitApplied", limitField != null);
            JsonNode output = connection.rpc("tools/call", json.createObjectNode().put("name", tool).set("arguments", arguments), true);
            b.require(!output.path("isError").asBoolean(), "StepSearch工具返回执行失败");
            b.require(output.path("content").isArray() || output.has("structuredContent"), "StepSearch工具返回内容格式异常");
            ObjectNode row = json.createObjectNode().put("kind", tool).put("retrievedAt", Instant.now().toString());
            row.set("mcpResult", output.deepCopy());
            var urls = row.putArray("sourceUrls");
            Set<String> found = new LinkedHashSet<>();
            if (tool.equals("web_search")) {
                collectUrls(output.path("structuredContent"), found, 0);
                for (JsonNode part : output.path("content")) {
                    if (part.path("type").asText().equals("resource_link")) addUrl(part.path("uri").asText(), found);
                    if (part.path("type").asText().equals("text")) {
                        try { collectUrls(json.readTree(part.path("text").asText()), found, 0); }
                        catch (RuntimeException ignored) { /* 非JSON搜索文本保留为线索，不从正文猜测URL授权。 */ }
                    }
                }
                found.stream().limit(limit).forEach(urls::add);
                b.limitations.add("搜索返回内容仅为线索，不能声称已阅读全文。只有结构化URL字段可授权后续读取；非结构化文本中的链接不自动授权。");
            } else {
                row.putObject("_links").putObject("self").put("href", input);
                b.limitations.add("网页内容可能截断、包含二手转述或访问限制；不能把网页读取成功直接解释为事实已核验或论文全文已取得。");
            }
            b.records.add(row); b.total = 1; b.complete = true;
        } catch (CancellationException error) { throw error;
        } catch (RuntimeException error) {
            checkCancelled(cancelled); b.status = SourceStatus.FAILED; b.complete = false;
            b.limitations.add(error instanceof OfficialApiHttpClient.ApiFailure ? error.getMessage()
                    : "StepSearch连接、协议或响应异常（" + error.getClass().getSimpleName() + "），未自动重试");
        } finally { connection.close(); }
        return b.result();
    }

    private final class Connection {
        private final SourceBuffer b;
        private final BooleanSupplier cancelled;
        private final long deadline = System.nanoTime() + timeout.toNanos();
        private String session, protocol;
        private int sequence;
        Connection(SourceBuffer b, BooleanSupplier cancelled) { this.b = b; this.cancelled = cancelled; }

        JsonNode rpc(String method, JsonNode parameters, boolean reply) {
            ObjectNode body = json.createObjectNode().put("jsonrpc", "2.0").put("method", method);
            body.set("params", parameters.deepCopy());
            if (method.equals("initialize")) ((ObjectNode) body.path("params")).putObject("clientInfo").put("name", "TargetSearch").put("version", "0.1");
            int id = ++sequence; if (reply) body.put("id", id);
            byte[] response = send("POST", body);
            if (!reply) return json.createObjectNode();
            String content = new String(response, StandardCharsets.UTF_8).replace(apiKey, "[REDACTED]");
            JsonNode envelope = null;
            if (content.stripLeading().startsWith("{")) envelope = json.readTree(content);
            else {
                for (String event : content.replace("\r\n", "\n").split("\n\n")) {
                    StringJoiner data = new StringJoiner("\n");
                    for (String line : event.split("\n")) if (line.startsWith("data:")) data.add(line.substring(5).stripLeading());
                    if (data.length() == 0) continue;
                    JsonNode candidate = json.readTree(data.toString());
                    if (candidate.has("id") && candidate.path("id").asInt(-1) == id) { envelope = candidate; break; }
                }
            }
            b.require(envelope != null && envelope.path("jsonrpc").asText().equals("2.0") && envelope.path("id").asInt(-1) == id,
                    "StepSearch JSON-RPC响应编号或格式不匹配");
            b.require(!envelope.has("error") && envelope.path("result").isObject(), "StepSearch返回JSON-RPC错误或无有效结果");
            return envelope.path("result");
        }

        byte[] send(String method, ObjectNode body) {
            checkCancelled(cancelled);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new OfficialApiHttpClient.ApiFailure("StepSearch调用超过总等待预算");
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining))
                    .header("Authorization", "Bearer " + apiKey).header("Accept", "application/json, text/event-stream");
            if (session != null) builder.header("Mcp-Session-Id", session);
            if (protocol != null) builder.header("MCP-Protocol-Version", protocol);
            if (body == null) builder.DELETE();
            else builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            int index = b.requests.size(); Instant started = Instant.now();
            b.requests.add(new RequestAudit(method, endpoint.toString(), body == null ? null : body.deepCopy(), started, null, 0, "MCP"));
            CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(builder.build(), info -> new OfficialApiHttpClient.LimitedBodySubscriber());
            try {
                while (true) {
                    checkCancelled(cancelled);
                    remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new OfficialApiHttpClient.ApiFailure("StepSearch调用超过总等待预算");
                    try {
                        HttpResponse<byte[]> response = future.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
                        b.requests.set(index, new RequestAudit(method, endpoint.toString(), body == null ? null : body.deepCopy(), started, Instant.now(), response.statusCode(), "MCP"));
                        if (response.statusCode() < 200 || response.statusCode() >= 300) {
                            String providerType = "";
                            try { providerType = json.readTree(new String(response.body(), StandardCharsets.UTF_8)).path("error").path("type").asText(); }
                            catch (RuntimeException ignored) { }
                            if (providerType.equals("real_name_required")) {
                                b.metadata.put("providerErrorType", providerType);
                                throw new OfficialApiHttpClient.ApiFailure("StepSearch账号尚未完成实名认证（HTTP 403，real_name_required）；请在https://account.stepfun.com/security?action=realname完成核验后重试，未取得联网检索证据");
                            }
                            throw new OfficialApiHttpClient.ApiFailure("StepSearch HTTP " + response.statusCode());
                        }
                        if (session == null) session = response.headers().firstValue("Mcp-Session-Id").orElse(null);
                        return response.body();
                    } catch (TimeoutException ignored) { }
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); throw new CancellationException("StepSearch请求被中断");
            } catch (ExecutionException error) { throw new OfficialApiHttpClient.ApiFailure("StepSearch连接或响应读取失败，未自动重试");
            } finally {
                if (!future.isDone()) future.cancel(true);
                RequestAudit audit = b.requests.get(index);
                if (audit.retrievedAt() == null) b.requests.set(index, new RequestAudit(audit.method(), audit.url(), audit.requestBody(), started, Instant.now(), audit.httpStatus(), "MCP"));
            }
        }
        void close() {
            if (session != null && !Thread.currentThread().isInterrupted() && !cancelled.getAsBoolean() && System.nanoTime() < deadline) {
                try { send("DELETE", null); } catch (RuntimeException ignored) { /* 关闭失败不重试业务请求；服务器可按自身租约回收。 */ }
            }
        }
    }

    private String findField(JsonNode schema, List<String> candidates) {
        return candidates.stream().filter(name -> schema.path("properties").has(name)).findFirst().orElse(null);
    }
    private void collectUrls(JsonNode node, Set<String> urls, int depth) {
        if (node == null || depth > 8 || urls.size() >= 30) return;
        if (node.isObject()) for (var field : node.properties()) {
            if (Set.of("url", "link", "href", "uri").contains(field.getKey()) && field.getValue().isString()) addUrl(field.getValue().asText(), urls);
            else if (field.getValue().isObject() || field.getValue().isArray()) collectUrls(field.getValue(), urls, depth + 1);
        } else if (node.isArray()) for (JsonNode child : node) collectUrls(child, urls, depth + 1);
    }
    private void addUrl(String value, Set<String> urls) { if (publicUrl(value)) urls.add(value); }
    public static boolean publicUrl(String value) {
        try {
            if (value == null || value.length() > 2000) return false;
            URI url = URI.create(value); String host = url.getHost();
            if (!Set.of("http", "https").contains(url.getScheme()) || host == null || url.getUserInfo() != null || url.getFragment() != null) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            if (!lower.contains(".") || lower.contains(":") || lower.matches("[0-9.]+") || lower.endsWith(".localhost") || lower.endsWith(".local")) return false;
            String query = url.getRawQuery();
            return query == null || !query.toLowerCase(Locale.ROOT).matches(".*(?:^|&)(?:api_?key|key|token|access_token|password|authorization)=.*");
        } catch (RuntimeException error) { return false; }
    }
    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("StepSearch调用已取消");
    }
}
