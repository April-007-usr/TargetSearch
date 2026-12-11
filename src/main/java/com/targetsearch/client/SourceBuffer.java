package com.targetsearch.client;

import com.targetsearch.model.collection.CollectionResult.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.List;

/** 每个来源独立持有，部分页失败仍保留此前已获取的记录。 */
public class SourceBuffer {
    public final String source;
    public final List<JsonNode> records = new ArrayList<>();
    public final List<RequestAudit> requests = new ArrayList<>();
    public final List<String> limitations = new ArrayList<>();
    public final ObjectNode metadata = JsonMapper.builder().build().createObjectNode();
    public long total = -1;
    public boolean complete = false;
    public SourceStatus status = SourceStatus.SUCCESS;

    public SourceBuffer(String source) { this.source = source; }

    public void require(boolean condition, String reason) {
        if (!condition) throw new OfficialApiHttpClient.ApiFailure(reason);
    }

    public void append(JsonNode array) {
        require(array.isArray(), "官方接口响应结构异常：预期记录数组");
        array.forEach(records::add);
    }

    public void truncated() {
        complete = false;
        limitations.add("达到分页采集上限；已返回记录不代表全部结果");
    }

    public SourceResult result() {
        SourceStatus resolved = status == SourceStatus.SUCCESS && complete && records.isEmpty() && !metadata.has("tractability")
                ? SourceStatus.NO_HITS : status;
        return new SourceResult(source, resolved, complete, total, List.copyOf(records), metadata,
                List.copyOf(requests), List.copyOf(limitations));
    }
}
