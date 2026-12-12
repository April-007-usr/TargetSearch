package com.targetsearch.service;

import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.math.BigDecimal;

/** 原始数据不变；确定性字段投影、全量统计与分层抽样供章节写作使用。 */
@Service
public class IdentityEvidenceService {
    private static final int RECORD_BUDGET = 24_000;
    private final JsonMapper json = JsonMapper.builder().build();
    private final JsonNode interpretationGuide;
    public IdentityEvidenceService(@Value("classpath:prompts/first_targetIndentity/evidence-methods.json") Resource methods) throws IOException {
        interpretationGuide = json.readTree(methods.getContentAsString(StandardCharsets.UTF_8));
    }
    public record Prepared(String context, Set<String> references, List<InputCoverage> coverage) {}
    public JsonNode interpretationGuide() { return interpretationGuide.deepCopy(); }

    public Prepared prepare(Identity identity, List<SourceResult> sources, String sectionId) {
        ObjectNode context = json.createObjectNode().put("sectionId", sectionId).put("identityEvidenceId", "identity:verified");
        context.set("identity", json.valueToTree(identity));
        context.set("interpretationGuide", interpretationGuide);
        Set<String> references = new TreeSet<>(Set.of("identity:verified", "methods:interpretation"));
        List<InputCoverage> coverage = new ArrayList<>();
        var inputs = context.putArray("sources");
        for (SourceResult source : sources) {
            String name = source.source();
            ObjectNode input = inputs.addObject().put("source", name).put("status", source.status().name())
                    .put("collectionComplete", source.complete()).put("reportedTotal", source.total())
                    .put("collectedRecords", source.records().size()).put("statusEvidenceId", name + ":status");
            input.set("collectionLimitations", json.valueToTree(source.limitations()));
            references.add(name + ":status");
            boolean usable = source.status() == SourceStatus.SUCCESS || source.status() == SourceStatus.NO_HITS;
            ObjectNode statistics = statistics(source, usable);
            if (usable) {
                input.put("summaryEvidenceId", name + ":summary").set("statistics", modelStatistics(name, statistics));
                references.add(name + ":summary");
            }
            JsonNode metadata = "open-targets".equals(name)
                    ? fields(source.metadata(), "apiSchema", "associationQuery", "smallMoleculeTractability") : source.metadata();
            boolean metadataIncluded = usable && !metadata.isEmpty() && metadata.toString().length() <= 8_000;
            if (metadataIncluded) {
                input.put("metadataEvidenceId", name + ":metadata").set("metadata", metadata);
                references.add(name + ":metadata");
            }
            var records = input.putArray("records");
            List<JsonNode> projected = usable ? source.records().stream().map(record -> project(name, record)).toList() : List.of();
            int budget = RECORD_BUDGET;
            boolean reduced = false;
            for (int index : selectionOrder(name, projected)) {
                String evidenceId = name + ":" + (index + 1);
                JsonNode data = projected.get(index);
                ObjectNode record = json.createObjectNode().put("evidenceId", evidenceId);
                record.set("data", data);
                int length = record.toString().length();
                if (length > budget) continue;
                budget -= length;
                records.add(record);
                references.add(evidenceId);
                reduced |= data.has("projectionLimits");
            }
            boolean limited = records.size() < source.records().size() || reduced
                    || (usable && !metadata.isEmpty() && !metadataIncluded);
            input.put("providedRecords", records.size()).put("modelInputLimited", limited)
                    .put("fieldsReduced", true).put("summarizedRecords", usable ? source.records().size() : 0);
            input.put("selectionMethod", "按原始分类/来源分层选取，编号始终对应原始 records；统计覆盖全部已采集记录，不代表全部数据库记录");
            coverage.add(new InputCoverage(name, source.records().size(), records.size(), metadataIncluded,
                    limited, usable ? source.records().size() : 0, true, statistics));
        }
        context.set("allowedEvidenceIds", json.valueToTree(references));
        return new Prepared(context.toString(), Set.copyOf(references), List.copyOf(coverage));
    }

    private ObjectNode statistics(SourceResult source, boolean usable) {
        ObjectNode stats = json.createObjectNode().put("scope", "collected_records_only")
                .put("recordCount", usable ? source.records().size() : 0)
                .put("collectionComplete", source.complete()).put("officialTotal", source.total())
                .put("usable", usable);
        if (!usable) return stats;
        List<JsonNode> records = source.records();
        switch (source.source()) {
            case "clinvar" -> {
                for (String kind : List.of("germline_classification", "clinical_impact_classification", "oncogenicity_classification")) {
                    ObjectNode group = stats.putObject(kind);
                    Map<String, Long> descriptions = new TreeMap<>(), reviews = new TreeMap<>();
                    for (JsonNode record : records) {
                        count(descriptions, record.path(kind).path("description").asText());
                        count(reviews, record.path(kind).path("review_status").asText());
                    }
                    group.set("classificationCounts", distribution(descriptions));
                    group.set("reviewStatusCounts", distribution(reviews));
                    Map<CrossGroup, Long> combinations = new LinkedHashMap<>();
                    for (JsonNode record : records) combinations.merge(crossGroup(record, kind), 1L, Long::sum);
                    var cross = group.putArray("classificationGeneReviewCrossTab");
                    long included = 0;
                    for (var entry : combinations.entrySet().stream()
                            .sorted(Map.Entry.<CrossGroup, Long>comparingByValue().reversed()).limit(80).toList()) {
                        CrossGroup key = entry.getKey();
                        cross.addObject().put("classification", key.classification()).put("geneScope", key.geneScope())
                                .put("reviewStatus", key.reviewStatus()).put("variantType", key.variantType()).put("count", entry.getValue());
                        included += entry.getValue();
                    }
                    group.put("otherCombinationRecords", records.size() - included);
                    var byScope = group.putArray("byGeneScope");
                    for (String scope : List.of("single_gene", "multi_gene", "unknown_gene_count")) {
                        Map<String, Long> scopedCounts = new TreeMap<>();
                        long scopedTotal = 0;
                        for (var combination : combinations.entrySet()) if (scope.equals(combination.getKey().geneScope())) {
                            scopedCounts.merge(combination.getKey().classification(), combination.getValue(), Long::sum);
                            scopedTotal += combination.getValue();
                        }
                        ObjectNode scoped = byScope.addObject().put("geneScope", scope).put("recordCount", scopedTotal);
                        scoped.set("classificationCounts", distribution(scopedCounts));
                    }
                }
                long multiGene = records.stream().filter(r -> geneCount(r) > 1).count();
                stats.put("multiGeneRecords", multiGene);
                stats.put("missingGeneRecords", records.stream().filter(r -> geneCount(r) == 0).count());
                stats.put("singleGeneRecords", records.size() - multiGene - stats.path("missingGeneRecords").asLong());
            }
            case "open-targets" -> {
                Set<String> diseaseIds = new HashSet<>();
                Map<String, Long> counts = new TreeMap<>();
                Map<String, Double> max = new TreeMap<>();
                for (JsonNode record : records) {
                    String disease = record.path("disease").path("id").asText();
                    if (!disease.isBlank()) diseaseIds.add(disease);
                    Set<String> seen = new HashSet<>();
                    for (JsonNode score : record.path("datasourceScores")) {
                        String id = score.path("id").asText();
                        if (id.isBlank()) continue;
                        if (seen.add(id)) counts.merge(id, 1L, Long::sum);
                        if (score.path("score").isNumber()) max.merge(id, score.path("score").asDouble(), Math::max);
                    }
                }
                stats.put("distinctDiseaseIds", diseaseIds.size());
                var summaries = stats.putArray("datasourceScores");
                counts.forEach((id, count) -> {
                    ObjectNode item = summaries.addObject().put("id", id).put("associationRecordCount", count);
                    item.put("evidenceCategory", "europepmc".equals(id) ? "literature_cooccurrence"
                            : Set.of("gwas_credible_sets", "gene_burden", "eva").contains(id) ? "genetic_association" : "not_classified_by_this_guide");
                    if (max.containsKey(id)) item.put("maxObservedSourceScore", max.get(id));
                });
                stats.put("scoreMeaning", "按原始 datasource id 统计，不将综合 score 当作遗传评分；最大值仅为本次采集记录中的描述统计");
            }
            case "gwas" -> {
                Set<String> studies = new HashSet<>();
                for (JsonNode record : records) {
                    String id = record.path("study_accession").asText(record.path("accession_id").asText());
                    if (!id.isBlank()) studies.add(id);
                }
                stats.put("distinctProvidedStudyIds", studies.size());
                stats.put("mappingMeaning", "mapped_gene 位置映射不等于因果基因；不计算统一遗传评分");
            }
            case "open-targets-genetics" -> {
                Map<String, Long> datasourceCounts = new TreeMap<>();
                Set<String> studies = new HashSet<>();
                for (JsonNode record : records) {
                    count(datasourceCounts, record.path("datasourceId").asText());
                    String study = record.path("studyId").asText("");
                    if (study.isBlank()) study = record.path("credibleSet").path("study").path("id").asText();
                    if (!study.isBlank()) studies.add(study);
                }
                stats.set("datasourceRecordCounts", distribution(datasourceCounts));
                stats.put("distinctProvidedStudyIds", studies.size());
                stats.put("interpretation", "具体研究/变异证据与关联汇总分开；score/resourceScore保留原始口径，不能当作统一因果概率");
            }
            default -> { }
        }
        return stats;
    }

    private JsonNode modelStatistics(String source, ObjectNode statistics) {
        if (!"clinvar".equals(source)) return statistics;
        ObjectNode model = statistics.deepCopy();
        // 正文推理只给联合分布与按基因范围分组的计数，避免把全局边际计数误套到单基因；完整统计仍供审计下载。
        for (String kind : List.of("germline_classification", "clinical_impact_classification", "oncogenicity_classification")) {
            if (model.path(kind).isObject()) {
                ((ObjectNode) model.path(kind)).remove("classificationCounts");
                ((ObjectNode) model.path(kind)).remove("reviewStatusCounts");
            }
        }
        return model;
    }

    private JsonNode distribution(Map<String, Long> counts) {
        ObjectNode result = json.createObjectNode().put("distinctLabels", counts.size());
        var groups = result.putArray("groups");
        long included = 0;
        for (var entry : counts.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).limit(20).toList()) {
            groups.addObject().put("label", entry.getKey()).put("count", entry.getValue());
            included += entry.getValue();
        }
        result.put("otherLabelRecords", counts.values().stream().mapToLong(Long::longValue).sum() - included);
        return result;
    }

    private static void count(Map<String, Long> counts, String value) {
        counts.merge(value.isBlank() ? "(not provided)" : value, 1L, Long::sum);
    }
    private static long geneCount(JsonNode record) {
        Set<String> genes = new HashSet<>();
        for (JsonNode gene : record.path("genes")) {
            String name = gene.path("symbol").asText(gene.path("geneid").asText());
            if (!name.isBlank()) genes.add(name);
        }
        return genes.size();
    }
    private record CrossGroup(String classification, String geneScope, String reviewStatus, String variantType) {}
    private static String label(String value) { return value.isBlank() ? "(not provided)" : value; }
    private static CrossGroup crossGroup(JsonNode record, String kind) {
        long genes = geneCount(record);
        return new CrossGroup(label(record.path(kind).path("description").asText()),
                genes == 0 ? "unknown_gene_count" : genes == 1 ? "single_gene" : "multi_gene",
                label(record.path(kind).path("review_status").asText()), label(record.path("obj_type").asText()));
    }

    private List<Integer> selectionOrder(String source, List<JsonNode> records) {
        LinkedHashSet<Integer> order = new LinkedHashSet<>();
        Set<String> seen = new HashSet<>();
        // 先保障不同原始类别和证据来源有代表，再填充其余记录；不依赖 API 返回顺序截取前 N 条。
        for (int i = 0; i < records.size(); i++) {
            JsonNode record = records.get(i);
            Set<String> groups = new LinkedHashSet<>();
            if ("clinvar".equals(source)) {
                for (String kind : List.of("germline_classification", "clinical_impact_classification", "oncogenicity_classification"))
                    groups.add(kind + ":" + crossGroup(record, kind));
            } else if ("open-targets".equals(source)) {
                for (JsonNode item : record.path("datasourceScores")) groups.add("datasource:" + item.path("id").asText());
            } else if ("gwas".equals(source)) groups.add("study:" + record.path("study_accession").asText(record.path("accession_id").asText()));
            else if ("open-targets-genetics".equals(source)) groups.add("source:" + record.path("datasourceId").asText()
                    + ":disease:" + record.path("disease").path("id").asText());
            boolean novel = false;
            for (String group : groups) novel |= seen.add(group);
            if (novel) order.add(i);
        }
        for (int i = 0; i < records.size(); i++) order.add(i);
        return List.copyOf(order);
    }

    private JsonNode project(String source, JsonNode record) {
        ObjectNode result;
        switch (source) {
            case "hgnc" -> result = fields(record, "symbol", "name", "hgnc_id", "status", "alias_symbol", "ensembl_gene_id", "uniprot_ids", "location", "gene_group");
            case "ensembl" -> result = fields(record, "id", "display_name", "species", "biotype", "seq_region_name", "start", "end", "strand", "assembly_name", "canonical_transcript");
            case "uniprot" -> {
                result = fields(record, "primaryAccession", "entryType", "organism", "genes", "entryAudit");
                result.put("proteinName", record.path("proteinDescription").path("recommendedName").path("fullName").path("value").asText());
                var comments = result.putArray("comments");
                for (JsonNode item : record.path("comments")) if (Set.of("SIMILARITY", "FUNCTION", "ACTIVITY REGULATION", "TISSUE SPECIFICITY", "SUBCELLULAR LOCATION").contains(item.path("commentType").asText())) {
                    ObjectNode comment = comments.addObject().put("commentType", item.path("commentType").asText());
                    var texts = comment.putArray("texts");
                    for (JsonNode text : item.path("texts")) texts.add(text.path("value").asText());
                    if (item.has("subcellularLocations")) comment.set("subcellularLocations", item.path("subcellularLocations"));
                }
                var features = result.putArray("features");
                for (JsonNode item : record.path("features")) if (Set.of("Domain", "Region", "Transmembrane", "Topological domain").contains(item.path("type").asText()))
                    features.add(fields(item, "type", "description", "location"));
            }
            case "interpro" -> {
                result = json.createObjectNode();
                result.set("metadata", fields(record.path("metadata"), "accession", "name", "type", "source_database"));
                var proteins = result.putArray("proteins");
                for (JsonNode protein : record.path("proteins")) {
                    ObjectNode compact = fields(protein, "accession", "protein_length");
                    var locations = compact.putArray("entry_protein_locations");
                    for (JsonNode location : protein.path("entry_protein_locations")) locations.add(fields(location, "fragments"));
                    proteins.add(compact);
                }
            }
            case "clinvar" -> {
                result = fields(record, "uid", "accession", "accession_version", "obj_type", "title", "protein_change", "molecular_consequence_list");
                var genes = result.putArray("genes");
                for (JsonNode gene : record.path("genes")) genes.add(fields(gene, "symbol", "geneid"));
                for (String kind : List.of("germline_classification", "clinical_impact_classification", "oncogenicity_classification")) {
                    ObjectNode classification = fields(record.path(kind), "description", "review_status", "last_evaluated");
                    var traits = classification.putArray("traits");
                    for (JsonNode trait : record.path(kind).path("trait_set")) traits.add(fields(trait, "trait_name", "trait_xrefs"));
                    result.set(kind, classification);
                }
            }
            case "open-targets" -> {
                result = json.createObjectNode();
                result.set("disease", fields(record.path("disease"), "id", "name"));
                if (record.has("score")) result.set("score", record.path("score"));
                var scores = result.putArray("datasourceScores");
                for (JsonNode score : record.path("datasourceScores")) scores.add(fields(score, "id", "score"));
            }
            case "gwas" -> {
                result = fields(record, "association_id", "p_value", "pvalue", "pvalue_mantissa", "pvalue_exponent", "pvalue_description", "mapped_genes", "risk_allele", "risk_frequency", "or_per_copy_num", "beta", "beta_num", "beta_unit", "beta_direction", "study_accession", "accession_id", "pubmed_id", "study", "efo_traits", "bg_efo_traits", "reported_trait", "trait", "locations", "snp_allele", "ci_lower", "ci_upper", "loci");
                try {
                    BigDecimal p = new BigDecimal(record.path("p_value").asText(record.path("pvalue").asText()));
                    if (p.signum() > 0 && p.compareTo(BigDecimal.ONE) <= 0) {
                        p = p.stripTrailingZeros();
                        int exponent = p.precision() - p.scale() - 1;
                        ObjectNode interpretation = result.putObject("computedPValueInterpretation");
                        interpretation.put("scientificNotation", p.movePointLeft(exponent).stripTrailingZeros().toPlainString() + "E" + exponent);
                        interpretation.put("orderOfMagnitudeExponent", exponent);
                        interpretation.put("belowConventionalGenomeWideReference", p.compareTo(new BigDecimal(
                                interpretationGuide.path("gwasStatistics").path("conventionalGenomeWideReference").asText())) < 0);
                        interpretation.put("referenceScope", "通用参考，不替代研究预设阈值；不能由p值推出效应大小");
                    }
                } catch (NumberFormatException ignored) { /* 原始p值缺失/无效时不生成解释。 */ }
            }
            case "open-targets-genetics" -> result = fields(record, "id", "datasourceId", "datatypeId", "score", "resourceScore",
                    "target", "disease", "diseaseFromSource", "studyId", "studyOverview", "studySampleSize", "studyCases",
                    "ancestry", "pValueMantissa", "pValueExponent", "beta", "oddsRatio", "betaConfidenceIntervalLower",
                    "betaConfidenceIntervalUpper", "oddsRatioConfidenceIntervalLower", "oddsRatioConfidenceIntervalUpper",
                    "clinicalSignificances", "confidence", "literature", "variantRsId", "variant", "credibleSet", "qualityControls");
            case "omim" -> {
                JsonNode entry = record.path("entry");
                result = fields(entry, "mimNumber", "titles");
                ObjectNode geneMap = fields(entry.path("geneMap"), "approvedGeneSymbol", "geneName", "geneSymbols", "chromosome", "cytoLocation", "phenotypeMapList");
                result.set("geneMap", geneMap);
            }
            default -> result = json.createObjectNode();
        }
        // 按注释的重要性分配文本预算，长文本保留完整句子；裁减不改变原始记录。
        List<String> limits = new ArrayList<>();
        JsonNode bounded = bound(result, "", limits, 600);
        if (!limits.isEmpty()) ((ObjectNode) bounded).set("projectionLimits", json.valueToTree(limits));
        return bounded;
    }

    private JsonNode bound(JsonNode node, String path, List<String> limits, int textLimit) {
        if (node.isString() && node.asText().length() > textLimit) {
            BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ENGLISH);
            sentences.setText(node.asText());
            int end = sentences.preceding(textLimit + 1);
            limits.add(path + ": sentence budget " + textLimit + ", original chars " + node.asText().length());
            String text = end <= 0 ? "[OMITTED: no complete sentence within field budget]"
                    : node.asText().substring(0, end).strip() + " [TRUNCATED AFTER COMPLETE SENTENCE]";
            return json.getNodeFactory().stringNode(text);
        }
        if (node.isArray()) {
            var array = json.createArrayNode();
            int count = 0;
            for (JsonNode item : node) { if (count == 32) break; array.add(bound(item, path + "[" + count++ + "]", limits, textLimit)); }
            if (node.size() > 32) limits.add(path + ": first 32 of " + node.size());
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = json.createObjectNode();
            int annotationLimit = switch (node.path("commentType").asText()) {
                case "FUNCTION" -> 4000;
                case "ACTIVITY REGULATION" -> 2400;
                case "TISSUE SPECIFICITY" -> 1600;
                case "SIMILARITY" -> 1200;
                default -> textLimit;
            };
            node.properties().forEach(entry -> object.set(entry.getKey(), bound(entry.getValue(), path + "." + entry.getKey(), limits,
                    "texts".equals(entry.getKey()) ? annotationLimit : textLimit)));
            return object;
        }
        return node;
    }

    private ObjectNode fields(JsonNode node, String... names) {
        ObjectNode result = json.createObjectNode();
        for (String name : names) if (node.hasNonNull(name)) result.set(name, node.get(name));
        return result;
    }
}
