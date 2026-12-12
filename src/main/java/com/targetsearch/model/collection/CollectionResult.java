package com.targetsearch.model.collection;

import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

/** 原始记录及采集审计与模型分析分开返回。 */
public record CollectionResult(String requestId, String target, String status, Identity identity,
        long elapsedMs, String message, List<SourceResult> sources, List<String> limitations, Analysis analysis) {
    public record Identity(String symbol, String hgncId, String ensemblGeneId, String uniprotAccession,
            int taxonId, String organism, boolean reviewed, List<String> aliases) {}

    public enum SourceStatus { SUCCESS, NO_HITS, FAILED, NOT_CONFIGURED }

    public record RequestAudit(String method, String url, JsonNode requestBody, Instant requestedAt,
            Instant retrievedAt, int httpStatus, String release) {}

    public record SourceResult(String source, SourceStatus status, boolean complete, long total,
            List<JsonNode> records, JsonNode metadata, List<RequestAudit> requests, List<String> limitations) {}

    public record Analysis(String status, String answer, long elapsedMs, String message,
            List<InputCoverage> inputCoverage, List<SectionAnalysis> sections, JsonNode interpretationGuide,
            List<SourceResult> toolSources) {
        public Analysis { toolSources = toolSources == null ? List.of() : List.copyOf(toolSources); }
        /** 兼容原分析入口与旧Redis结果；新增工具证据默认为空。 */
        public Analysis(String status, String answer, long elapsedMs, String message, List<InputCoverage> inputCoverage,
                List<SectionAnalysis> sections, JsonNode interpretationGuide) {
            this(status, answer, elapsedMs, message, inputCoverage, sections, interpretationGuide, List.of());
        }
    }
    public record SectionAnalysis(String id, String title, String status, String answer, long elapsedMs,
            String message, List<InputCoverage> inputCoverage) {}
    public record InputCoverage(String source, int collectedRecords, int providedRecords, boolean metadataIncluded,
            boolean limited, int summarizedRecords, boolean fieldsReduced, JsonNode statistics) {}
}
