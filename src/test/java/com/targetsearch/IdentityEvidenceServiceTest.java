package com.targetsearch;

import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.service.IdentityEvidenceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.core.io.ClassPathResource;
import static org.junit.jupiter.api.Assertions.*;

class IdentityEvidenceServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final IdentityEvidenceService service;
    IdentityEvidenceServiceTest() throws java.io.IOException {
        service = new IdentityEvidenceService(new ClassPathResource("prompts/first_targetIndentity/evidence-methods.json"));
    }
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606, "Homo sapiens", true, List.of());

    @Test void uniprotNestedEvidenceListsDoNotCrowdOutProteinAndDomains() {
        ObjectNode record = json.createObjectNode().put("primaryAccession", "Q96LB1");
        record.putObject("proteinDescription").putObject("recommendedName").putObject("fullName").put("value", "test protein");
        var comment = record.putArray("comments").addObject().put("commentType", "SIMILARITY");
        var text = comment.putArray("texts").addObject().put("value", "Belongs to a GPCR family.");
        text.putArray("evidences").addObject().put("irrelevantPayload", "X".repeat(30_000));
        var feature = record.putArray("features").addObject().put("type", "Transmembrane").put("description", "Helical");
        feature.putObject("location").putObject("start").put("value", 10);
        feature.putArray("evidences").addObject().put("irrelevantPayload", "X".repeat(30_000));
        String original = record.toString();
        var prepared = service.prepare(identity, List.of(source("uniprot", List.of(record), 1, true)), "1.1");
        JsonNode input = input(prepared);
        assertEquals(1, input.path("providedRecords").asInt());
        assertTrue(prepared.context().contains("Belongs to a GPCR family."));
        assertTrue(prepared.context().contains("Transmembrane"));
        assertFalse(prepared.context().contains("irrelevantPayload"));
        assertEquals(original, record.toString());
    }

    @Test void statisticsCoverAllCollectedRecordsAndRareLateCategoriesAreRepresented() {
        List<JsonNode> records = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            ObjectNode record = json.createObjectNode().put("uid", Integer.toString(i)).put("title", "variant " + i);
            record.putObject("germline_classification").put("description", i == 199 ? "Pathogenic" : "Uncertain significance")
                    .put("review_status", i == 199 ? "reviewed by expert panel" : "criteria provided, single submitter");
            var genes = record.putArray("genes");
            genes.addObject().put("symbol", "MRGPRX2");
            if (i == 199) genes.addObject().put("symbol", "OTHER");
            records.add(record);
        }
        var prepared = service.prepare(identity, List.of(source("clinvar", records, 300, false)), "1.3");
        JsonNode input = input(prepared);
        assertEquals(200, input.path("statistics").path("recordCount").asInt());
        assertEquals(200, input.path("summarizedRecords").asInt());
        assertTrue(input.path("providedRecords").asInt() < 200);
        assertTrue(input.path("modelInputLimited").asBoolean());
        assertFalse(input.path("statistics").path("collectionComplete").asBoolean());
        assertEquals(300, input.path("statistics").path("officialTotal").asInt());
        assertEquals(1, input.path("statistics").path("multiGeneRecords").asInt());
        assertTrue(prepared.references().contains("clinvar:200"));
        assertTrue(prepared.references().contains("clinvar:summary"));
        var groups = prepared.coverage().get(0).statistics().path("germline_classification").path("classificationCounts").path("groups");
        assertEquals(199, groups.get(0).path("count").asInt());
        assertEquals("Pathogenic", groups.get(1).path("label").asText());
        assertEquals(200, prepared.coverage().get(0).summarizedRecords());
    }

    @Test void allOpenTargetsDatasourceScoresContributeToStatisticsWithoutInventingGeneticScores() {
        List<JsonNode> records = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            ObjectNode row = json.createObjectNode().put("score", 0.8);
            row.putObject("disease").put("id", "EFO_" + i).put("name", "test disease " + i);
            row.putArray("datasourceScores").addObject().put("id", i == 399 ? "gwas_credible_sets" : "europepmc").put("score", 0.4);
            records.add(row);
        }
        var prepared = service.prepare(identity, List.of(source("open-targets", records, 400, true)), "1.2");
        assertTrue(prepared.references().contains("open-targets:400"));
        JsonNode statistics = input(prepared).path("statistics");
        assertEquals(400, statistics.path("distinctDiseaseIds").asInt());
        assertEquals(399, statistics.path("datasourceScores").get(0).path("associationRecordCount").asInt());
        assertEquals("gwas_credible_sets", statistics.path("datasourceScores").get(1).path("id").asText());
    }

    @Test void failedSourcesNeverBecomeUsableBiologicalStatisticsOrRecordReferences() {
        SourceResult failed = new SourceResult("gwas", SourceStatus.FAILED, false, 100,
                List.of(json.createObjectNode().put("association_id", 1)), json.createObjectNode(), List.of(), List.of("page failed"));
        var prepared = service.prepare(identity, List.of(failed), "1.3");
        assertFalse(prepared.references().contains("gwas:summary"));
        assertFalse(prepared.references().contains("gwas:1"));
        assertTrue(prepared.references().contains("gwas:status"));
        assertEquals(0, prepared.coverage().get(0).summarizedRecords());
        assertEquals(1, prepared.coverage().get(0).collectedRecords());
    }

    @Test void importantProteinAnnotationsSurviveAndLongerTextEndsAtSentenceBoundary() {
        ObjectNode protein = json.createObjectNode().put("primaryAccession", "Q96LB1");
        var comments = protein.putArray("comments");
        String function = "An experimentally annotated receptor function is supported by this study. ".repeat(34);
        comments.addObject().put("commentType", "FUNCTION").putArray("texts").addObject().put("value", function);
        comments.addObject().put("commentType", "ACTIVITY REGULATION").putArray("texts").addObject()
                .put("value", "Activated by ligand A. Inhibited by ligand B (By similarity).");
        comments.addObject().put("commentType", "TISSUE SPECIFICITY").putArray("texts").addObject().put("value", "Expressed in mast cells.");
        JsonNode input = input(service.prepare(identity, List.of(source("uniprot", List.of(protein), 1, true)), "1.1"));
        JsonNode data = input.path("records").get(0).path("data");
        assertEquals(function, data.path("comments").get(0).path("texts").get(0).asText());
        assertTrue(data.toString().contains("ligand B (By similarity)"));
        assertTrue(data.toString().contains("Expressed in mast cells."));
        ((ObjectNode) comments.get(0).path("texts").get(0)).put("value", function.repeat(3));
        data = input(service.prepare(identity, List.of(source("uniprot", List.of(protein), 1, true)), "1.1")).path("records").get(0).path("data");
        assertTrue(data.has("projectionLimits"));
        assertTrue(data.path("comments").get(0).path("texts").get(0).asText().endsWith("study. [TRUNCATED AFTER COMPLETE SENTENCE]"));
    }

    @Test void clinvarCrossTabPreservesClassificationGeneScopeReviewAndVariantTypeTogether() {
        List<JsonNode> rows = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ObjectNode row = json.createObjectNode().put("uid", "v" + i).put("obj_type", i < 2 ? "copy number loss" : "single nucleotide variant");
            row.putObject("germline_classification").put("description", i == 3 ? "Benign" : "Pathogenic")
                    .put("review_status", i < 2 ? "reviewed by expert panel" : "no assertion criteria provided");
            var genes = row.putArray("genes");
            genes.addObject().put("symbol", "MRGPRX2");
            if (i < 2) genes.addObject().put("symbol", "OTHER");
            rows.add(row);
        }
        JsonNode stats = input(service.prepare(identity, List.of(source("clinvar", rows, 4, true)), "1.3")).path("statistics");
        JsonNode cross = stats.path("germline_classification").path("classificationGeneReviewCrossTab");
        assertEquals(3, cross.size());
        assertEquals(2, cross.get(0).path("count").asInt());
        assertEquals("Pathogenic", cross.get(0).path("classification").asText());
        assertEquals("multi_gene", cross.get(0).path("geneScope").asText());
        assertEquals("copy number loss", cross.get(0).path("variantType").asText());
        assertEquals("reviewed by expert panel", cross.get(0).path("reviewStatus").asText());
        assertEquals(0, stats.path("germline_classification").path("otherCombinationRecords").asInt());
        JsonNode scopes = stats.path("germline_classification").path("byGeneScope");
        assertEquals("single_gene", scopes.get(0).path("geneScope").asText());
        assertEquals(2, scopes.get(0).path("recordCount").asInt());
        assertEquals(2, scopes.get(1).path("recordCount").asInt());
        assertFalse(stats.path("germline_classification").has("classificationCounts"));
    }

    @Test void pValueOrderAndInterpretationAreComputedWithoutCallingItAnEffectSize() {
        ObjectNode row = json.createObjectNode().put("association_id", 1).put("p_value", 0.000006);
        var prepared = service.prepare(identity, List.of(source("gwas", List.of(row), 1, true)), "1.3");
        JsonNode explanation = input(prepared).path("records").get(0).path("data").path("computedPValueInterpretation");
        assertEquals("6E-6", explanation.path("scientificNotation").asText());
        assertEquals(-6, explanation.path("orderOfMagnitudeExponent").asInt());
        assertFalse(explanation.path("belowConventionalGenomeWideReference").asBoolean());
        assertTrue(prepared.references().contains("methods:interpretation"));
        assertFalse(json.readTree(prepared.context()).path("interpretationGuide").isMissingNode());
    }

    @Test
    @EnabledIfSystemProperty(named = "research.identity.snapshot", matches = ".+")
    void replaysSavedCollectionWithoutCallingAnyExternalService() throws Exception {
        JsonNode saved = json.readTree(Files.readString(Path.of(System.getProperty("research.identity.snapshot"))));
        Identity savedIdentity = json.treeToValue(saved.path("identity"), Identity.class);
        List<SourceResult> savedSources = new ArrayList<>();
        for (JsonNode source : saved.path("sources")) savedSources.add(json.treeToValue(source, SourceResult.class));
        for (String section : List.of("1.1", "1.2", "1.3")) {
            Set<String> names = switch (section) {
                case "1.1" -> Set.of("hgnc", "uniprot", "ensembl", "interpro");
                case "1.2" -> Set.of("open-targets", "open-targets-genetics");
                default -> Set.of("gwas", "omim", "clinvar");
            };
            var prepared = service.prepare(savedIdentity, savedSources.stream().filter(source -> names.contains(source.source())).toList(), section);
            System.out.printf("Section %s evidenceChars=%d%n", section, prepared.context().length());
            for (var coverage : prepared.coverage()) {
                System.out.printf("  %s collected=%d summarized=%d representatives=%d limited=%s%n", coverage.source(),
                        coverage.collectedRecords(), coverage.summarizedRecords(), coverage.providedRecords(), coverage.limited());
                if (coverage.summarizedRecords() > 0) assertEquals(coverage.collectedRecords(), coverage.summarizedRecords());
                if ("uniprot".equals(coverage.source())) assertEquals(coverage.collectedRecords(), coverage.providedRecords());
            }
        }
    }

    private JsonNode input(IdentityEvidenceService.Prepared prepared) { return json.readTree(prepared.context()).path("sources").get(0); }
    private SourceResult source(String source, List<JsonNode> records, long total, boolean complete) {
        return new SourceResult(source, SourceStatus.SUCCESS, complete, total, records, json.createObjectNode(), List.of(), List.of());
    }
}
