package com.targetsearch.client;

import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.SourceResult;
import com.targetsearch.model.collection.CollectionResult.SourceStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 查询单个PDB条目的四类详情，保留原始字段及各接口状态。
 * 本类同步执行HTTP请求，多个条目的并行调度由后续结构服务负责。
 * 文档：https://www.ebi.ac.uk/pdbe/api/doc/pdb.html
 */
@Component
public class PdbeClient {
    private static final Pattern PDB_ID = Pattern.compile("(?:[1-9][a-z0-9]{3}|pdb_[a-z0-9]{8})");
    private record Part(String endpoint, String field) {}
    private static final List<Part> PARTS = List.of(new Part("summary", "summary"),
            new Part("experiment", "experiment"), new Part("ligand_monomers", "ligandMonomers"),
            new Part("publications", "publications"));
    private final OfficialApiHttpClient http;
    private final CollectionProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();

    public PdbeClient(OfficialApiHttpClient http, CollectionProperties properties) {
        this.http = http;
        this.properties = properties;
    }

    public SourceResult collect(String pdbId) { return collect(pdbId, () -> false); }

    /** 复用已有SourceResult；records最多一条，每个详情数组保留PDBe原始字段。 */
    public SourceResult collect(String pdbId, BooleanSupplier cancelled) {
        Objects.requireNonNull(cancelled, "cancelled不能为空");
        checkCancelled(cancelled);
        SourceBuffer buffer = new SourceBuffer("pdbe");
        try {
            String requested = pdbId == null ? "" : pdbId.trim().toLowerCase(Locale.ROOT);
            buffer.require(PDB_ID.matcher(requested).matches(), "PDB条目编号格式无效；未执行PDBe查询");
            String lookup = lookupId(requested);
            String base = Objects.requireNonNull(properties.getEndpoints().get("pdbe"), "缺少PDBe端点").replaceAll("/+$", "");
            URI uri = URI.create(base);
            buffer.require(uri.getHost() != null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getQuery() == null && uri.getFragment() == null, "PDBe端点配置无效");
            buffer.metadata.put("requestedPdbId", requested).put("pdbId", lookup).put("recordUnit", "PDB entry");
            ObjectNode datasets = buffer.metadata.putObject("datasets");
            for (Part part : PARTS) datasets.putObject(part.endpoint()).put("status", "SKIPPED").put("complete", false);
            ObjectNode record = json.createObjectNode().put("pdbId", lookup);
            SourceStatus summaryStatus = fetch(buffer, record, base, lookup, PARTS.get(0), cancelled);
            if (summaryStatus == SourceStatus.NO_HITS) {
                buffer.total = 0;
                buffer.complete = true;
                buffer.limitations.add("PDBe摘要接口未返回该条目；其余详情未查询，不据此断言RCSB没有该结构。");
                return buffer.result();
            }
            if (summaryStatus == SourceStatus.FAILED) {
                buffer.status = SourceStatus.FAILED;
                return buffer.result();
            }
            buffer.metadata.put("summaryFound", true);
            buffer.total = 1;
            buffer.records.add(record);
            boolean complete = true;
            for (Part part : PARTS.subList(1, PARTS.size())) {
                if (fetch(buffer, record, base, lookup, part, cancelled) == SourceStatus.FAILED) complete = false;
            }
            buffer.complete = complete;
            buffer.status = complete ? SourceStatus.SUCCESS : SourceStatus.FAILED;
            buffer.limitations.add("ligandMonomers仅覆盖此接口返回的非聚合物配体记录；不代表所有肽类/聚合物配体，也不能据此直接判定apo/holo状态或药理作用。");
            if (record.path("publications").isArray() && !record.path("publications").isEmpty()
                    && record.path("publications").valueStream().anyMatch(p -> !p.path("doi").isString() || p.path("doi").asText().isBlank())) {
                buffer.limitations.add("部分论文记录未提供DOI，保留原始缺失值，不根据题名补造。");
            }
        } catch (CancellationException error) {
            throw error;
        } catch (RuntimeException error) {
            checkCancelled(cancelled);
            buffer.status = SourceStatus.FAILED;
            buffer.complete = false;
            buffer.limitations.add(error instanceof OfficialApiHttpClient.ApiFailure ? error.getMessage()
                    : "PDBe响应或配置异常（" + error.getClass().getSimpleName() + "）");
        }
        return buffer.result();
    }

    private SourceStatus fetch(SourceBuffer buffer, ObjectNode record, String base, String id,
            Part part, BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        int auditStart = buffer.requests.size();
        ObjectNode state = (ObjectNode) buffer.metadata.path("datasets").path(part.endpoint());
        try {
            JsonNode response = http.get(URI.create(base + "/" + part.endpoint() + "/" + id), buffer.requests);
            checkCancelled(cancelled);
            int httpStatus = latestStatus(buffer, auditStart);
            if (httpStatus == 204) return noData(buffer, record, part, state, auditStart);
            JsonNode rows = entryRows(response, id, buffer);
            for (JsonNode row : rows) buffer.require(row.isObject(), "PDBe " + part.endpoint() + " 返回记录不是对象");
            if (rows.isEmpty()) return noData(buffer, record, part, state, auditStart);
            if ("summary".equals(part.endpoint())) {
                for (JsonNode row : rows) {
                    buffer.require(row.path("title").isString() && !row.path("title").asText().isBlank()
                            && row.path("experimental_method").isArray() && !row.path("experimental_method").isEmpty()
                            && row.path("experimental_method").valueStream().allMatch(method -> method.isString() && !method.asText().isBlank()),
                            "PDBe摘要缺少有效标题或实验方法");
                }
            }
            if ("ligand_monomers".equals(part.endpoint())) {
                for (JsonNode row : rows) buffer.require(row.path("chem_comp_id").isString()
                        && !row.path("chem_comp_id").asText().isBlank(), "PDBe配体记录缺少chem_comp_id");
            }
            record.set(part.field(), rows);
            return mark(state, SourceStatus.SUCCESS, rows.size(), auditStart, buffer);
        } catch (OfficialApiHttpClient.ApiFailure error) {
            checkCancelled(cancelled);
            if (latestStatus(buffer, auditStart) == 404) return noData(buffer, record, part, state, auditStart);
            return failed(buffer, state, part, auditStart, error.getMessage());
        } catch (CancellationException error) {
            throw error;
        } catch (RuntimeException error) {
            checkCancelled(cancelled);
            return failed(buffer, state, part, auditStart, "响应结构或配置异常（" + error.getClass().getSimpleName() + "）");
        }
    }

    private JsonNode entryRows(JsonNode response, String id, SourceBuffer buffer) {
        buffer.require(response.isObject() && response.size() == 1, "PDBe响应缺少唯一的PDB条目键");
        var entry = response.properties().iterator().next();
        String key = entry.getKey().toLowerCase(Locale.ROOT);
        buffer.require(PDB_ID.matcher(key).matches() && lookupId(key).equals(id), "PDBe响应的PDB编号与请求不一致");
        buffer.require(entry.getValue().isArray(), "PDBe条目详情不是数组");
        return entry.getValue();
    }

    /** 404/空数组只表示本接口无返回；摘要存在是解释可选详情无数据的前提。 */
    private SourceStatus noData(SourceBuffer buffer, ObjectNode record, Part part, ObjectNode state, int auditStart) {
        boolean summary = "summary".equals(part.endpoint());
        boolean ligand = "ligand_monomers".equals(part.endpoint());
        if (!summary && !record.has("summary")) return failed(buffer, state, part, auditStart, "摘要未核验，不能解释详情无数据");
        if ("experiment".equals(part.endpoint())) return failed(buffer, state, part, auditStart, "实验详情未返回，不能用零分辨率代替");
        if (ligand && record.path("summary").valueStream().anyMatch(row -> row.path("number_of_entities").path("ligand").asLong(0) > 0)) {
            return failed(buffer, state, part, auditStart, "摘要显示存在配体实体，但配体接口未返回记录，需核验缺口");
        }
        record.set(part.field(), json.createArrayNode());
        if (!summary) buffer.limitations.add("PDBe " + part.endpoint() + " 接口未返回记录；仅表示此接口无数据，不代表不存在相关配体或论文。");
        return mark(state, SourceStatus.NO_HITS, 0, auditStart, buffer);
    }

    private SourceStatus failed(SourceBuffer buffer, ObjectNode state, Part part, int auditStart, String reason) {
        state.put("status", "FAILED").put("complete", false).put("message", reason);
        if (buffer.requests.size() > auditStart) state.put("requestIndex", auditStart + 1);
        buffer.limitations.add("PDBe " + part.endpoint() + "：" + reason);
        return SourceStatus.FAILED;
    }

    private SourceStatus mark(ObjectNode state, SourceStatus status, int count, int auditStart, SourceBuffer buffer) {
        state.put("status", status.name()).put("complete", true).put("recordCount", count);
        if (buffer.requests.size() > auditStart) state.put("requestIndex", auditStart + 1);
        return status;
    }

    private static int latestStatus(SourceBuffer buffer, int auditStart) {
        return buffer.requests.size() > auditStart ? buffer.requests.get(buffer.requests.size() - 1).httpStatus() : 0;
    }

    private static String lookupId(String id) {
        return id.startsWith("pdb_0000") && id.substring(8).matches("[1-9][a-z0-9]{3}") ? id.substring(8) : id;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException("PDBe采集已取消，不再启动后续详情请求");
    }
}
