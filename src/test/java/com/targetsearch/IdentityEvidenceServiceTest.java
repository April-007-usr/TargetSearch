package com.targetsearch;

import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.service.IdentityEvidenceService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class IdentityEvidenceServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final IdentityEvidenceService service = new IdentityEvidenceService();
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
        var groups = input.path("statistics").path("germline_classification").path("classificationCounts").path("groups");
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

    private JsonNode input(IdentityEvidenceService.Prepared prepared) { return json.readTree(prepared.context()).path("sources").get(0); }
    private SourceResult source(String source, List<JsonNode> records, long total, boolean complete) {
        return new SourceResult(source, SourceStatus.SUCCESS, complete, total, records, json.createObjectNode(), List.of(), List.of());
    }
}
