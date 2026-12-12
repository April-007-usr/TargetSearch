package com.targetsearch.client;

import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.SourceResult;
import com.targetsearch.model.collection.CollectionResult.SourceStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 按UniProt交叉引用检索实验PDB条目。同步HTTP客户端，线程调度由上层负责。
 * 保留RCSB的identifier、score及附加字段，不把搜索分数解释为结构质量或药理证据。
 * 接口说明：https://search.rcsb.org/#search-by-uniprot-accession
 */
@Component
public class RcsbClient {
    private static final String REFERENCE = "rcsb_polymer_entity_container_identifiers.reference_sequence_identifiers.";
    private static final Pattern ACCESSION = Pattern.compile(
            "(?:[OPQ][0-9][A-Z0-9]{3}[0-9]|[A-NR-Z][0-9](?:[A-Z][A-Z0-9]{2}[0-9]){1,2})");
    // 同时支持传统4字符编号与扩展PDB编号，排除AlphaFold等计算模型标识。
    private static final Pattern PDB_ID = Pattern.compile("(?:[1-9][A-Z0-9]{3}|PDB_[A-Z0-9]{8})", Pattern.CASE_INSENSITIVE);
    private final OfficialApiHttpClient http;
    private final CollectionProperties properties;

    public RcsbClient(OfficialApiHttpClient http, CollectionProperties properties) {
        this.http = http;
        this.properties = properties;
    }

    public SourceResult collect(String uniprotAccession) {
        return collect(uniprotAccession, () -> false);
    }

    /** 上游应先核验身份；本类只检索给定accession，不重新执行HGNC/UniProt核验。 */
    public SourceResult collect(String uniprotAccession, BooleanSupplier cancelled) {
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        SourceBuffer buffer = new SourceBuffer("rcsb");
        try {
            String accession = uniprotAccession == null ? "" : uniprotAccession.trim().toUpperCase(Locale.ROOT);
            buffer.require(ACCESSION.matcher(accession).matches(), "UniProt accession格式无效；未执行RCSB查询");
            int pageSize = properties.getPageSize(), maxPages = properties.getMaxPages();
            buffer.require(pageSize >= 1 && pageSize <= 100 && maxPages >= 1 && maxPages <= 20, "RCSB分页配置无效");
            URI endpoint = URI.create(Objects.requireNonNull(properties.getEndpoints().get("rcsb"), "缺少RCSB端点"));
            buffer.require(endpoint.getHost() != null && ("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())), "RCSB端点配置无效");
            buffer.metadata.put("uniprotAccession", accession).put("returnType", "entry")
                    .put("resultsContentType", "experimental").put("sortBy", "rcsb_id").put("sortDirection", "asc")
                    .put("pageSize", pageSize).put("maxPages", maxPages);
            var queryIds = buffer.metadata.putArray("queryIds");
            buffer.limitations.add("本次按UniProt交叉引用查询实验结构条目；不包含预测模型，也不代表完整序列、野生型或特定配体状态。实验方法、分辨率与配体信息仍待结构详情查询。");
            Set<String> seen = new HashSet<>();
            for (int page = 0; page < maxPages; page++) {
                checkCancelled(cancelled);
                JsonNode response = http.exchange(endpoint, query(accession, buffer.records.size(), pageSize), Map.of(), buffer.requests);
                checkCancelled(cancelled);
                // 通用HTTP客户端将204规范为一个空对象结构，依靠真实审计状态识别无命中。
                if (buffer.requests.get(buffer.requests.size() - 1).httpStatus() == 204) {
                    buffer.require(page == 0, "RCSB后续分页意外返回无内容；结果未完整采集");
                    buffer.total = 0;
                    buffer.complete = true;
                    return buffer.result();
                }
                buffer.require("entry".equals(response.path("result_type").asText()), "RCSB返回类型不是entry，不能当作PDB条目清单");
                JsonNode total = response.path("total_count");
                buffer.require(total.isIntegralNumber() && total.canConvertToLong() && total.asLong() >= 0, "RCSB缺少有效total_count");
                long count = total.asLong();
                if (page == 0) buffer.total = count;
                else buffer.require(buffer.total == count, "RCSB分页总数发生变化；结果未完整采集，请重新查询");
                JsonNode hits = response.path("result_set");
                buffer.require(hits.isArray() && hits.size() <= pageSize, "RCSB的result_set缺失、格式异常或超出请求页大小");
                buffer.require(buffer.records.size() + (long) hits.size() <= count, "RCSB返回记录数量超过total_count");
                if (response.path("query_id").isString()) queryIds.add(response.path("query_id").asText());
                for (JsonNode hit : hits) {
                    String id = hit.path("identifier").asText("");
                    buffer.require(hit.isObject() && PDB_ID.matcher(id).matches(), "RCSB返回了无效的实验PDB条目编号");
                    buffer.require(seen.add(canonicalId(id)), "RCSB分页出现重复条目；结果集可能变化，不能标记为完整");
                    buffer.records.add(hit);
                }
                if (buffer.records.size() == count) {
                    buffer.complete = true;
                    return buffer.result();
                }
                buffer.require(!hits.isEmpty(), "RCSB分页提前返回空记录；结果未完整采集");
            }
            buffer.truncated();
        } catch (OfficialApiHttpClient.ApiFailure error) {
            checkCancelled(cancelled);
            buffer.status = SourceStatus.FAILED;
            buffer.complete = false;
            buffer.limitations.add(error.getMessage());
        } catch (CancellationException error) {
            throw error;
        } catch (RuntimeException error) {
            checkCancelled(cancelled);
            buffer.status = SourceStatus.FAILED;
            buffer.complete = false;
            buffer.limitations.add("RCSB响应或配置异常（" + error.getClass().getSimpleName() + "）");
        }
        return buffer.result();
    }

    private Map<String, Object> query(String accession, int start, int rows) {
        return Map.of("query", Map.of("type", "group", "logical_operator", "and", "nodes", List.of(
                        term(REFERENCE + "database_accession", accession), term(REFERENCE + "database_name", "UniProt"))),
                "return_type", "entry", "request_options", Map.of("results_content_type", List.of("experimental"),
                        "paginate", Map.of("start", start, "rows", rows),
                        "sort", List.of(Map.of("sort_by", "rcsb_id", "direction", "asc"))));
    }

    private Map<String, Object> term(String attribute, String value) {
        return Map.of("type", "terminal", "service", "text", "parameters",
                Map.of("attribute", attribute, "operator", "exact_match", "value", value));
    }

    /** 传统编号与其扩展别名代表同一条目，不能作为两条独立结构计数。 */
    private static String canonicalId(String id) {
        String upper = id.toUpperCase(Locale.ROOT);
        return upper.length() == 4 ? "PDB_0000" + upper : upper;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new CancellationException("RCSB采集已取消，不再启动后续分页");
        }
    }
}
