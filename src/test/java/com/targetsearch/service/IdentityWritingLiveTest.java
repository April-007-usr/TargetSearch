package com.targetsearch.service;

import com.targetsearch.agents.IdentityAgent;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 显式启用才消耗真实模型额度；回放采集数据，不重复请求官方来源。 */
@EnabledIfSystemProperty(named = "research.writing.live", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class IdentityWritingLiveTest {
    @Autowired IdentityAgent agent;

    @Test void generatesReviewableChapterFromSavedOfficialEvidence() throws Exception {
        JsonMapper json = JsonMapper.builder().build();
        JsonNode saved = json.readTree(Files.readString(Path.of(System.getProperty("research.identity.snapshot"))));
        Identity identity = json.treeToValue(saved.path("identity"), Identity.class);
        List<SourceResult> sources = new ArrayList<>();
        for (JsonNode source : saved.path("sources")) {
            if (!"open-targets-genetics".equals(source.path("source").asText())) sources.add(json.treeToValue(source, SourceResult.class));
        }
        String genetics = System.getProperty("research.ot.snapshot.input");
        if (genetics != null) sources.add(json.readValue(Files.readString(Path.of(genetics)), SourceResult.class));
        String gwas = System.getProperty("research.gwas.snapshot.input");
        if (gwas != null) {
            sources.removeIf(source -> "gwas".equals(source.source()));
            sources.add(json.readValue(Files.readString(Path.of(gwas)), SourceResult.class));
        }
        Analysis result = agent.analyze("writing-review-" + UUID.randomUUID(), identity, sources);
        Path output = Path.of(System.getProperty("research.writing.output-dir"));
        Files.createDirectories(output);
        Files.writeString(output.resolve("first-chapter.txt"), result.answer());
        Files.writeString(output.resolve("analysis.json"), json.writeValueAsString(result));
        System.out.printf("Writing review: status=%s sections=%d chars=%d%n", result.status(), result.sections().size(), result.answer().length());
        assertEquals("COMPLETED", result.status(), result.message());
        assertEquals(3, result.sections().size());
    }
}
