package com.targetsearch;

import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/** 显式启用才访问 Open Targets；不调用模型、不使用密钥。 */
@EnabledIfSystemProperty(named = "research.ot.live", matches = "true")
class OpenTargetsGeneticsLiveTest {
    @Test void queriesCurrentGeneticEvidenceSchemaAndKeepsStudyLevelFields() throws Exception {
        CollectionProperties config = new CollectionProperties();
        config.setMaxPages(8);
        IdentitySourceClients clients = new IdentitySourceClients(new OfficialApiHttpClient(config), config);
        Identity identity = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606, "Homo sapiens", true, List.of());
        SourceResult result = clients.collect("open-targets-genetics", identity);
        System.out.printf("Open Targets genetics: status=%s count=%d total=%d complete=%s requests=%d limitations=%s%n",
                result.status(), result.records().size(), result.total(), result.complete(), result.requests().size(), result.limitations());
        String output = System.getProperty("research.ot.snapshot.output");
        if (output != null) Files.writeString(Path.of(output), JsonMapper.builder().build().writeValueAsString(result));
        assertNotEquals(SourceStatus.FAILED, result.status(), result.limitations().toString());
        assertTrue(result.total() > 0, "Known MRGPRX2 genetic associations should be queried with explicit disease IDs");
        for (var record : result.records()) {
            assertEquals(identity.ensemblGeneId(), record.path("target").path("id").asText());
            assertFalse(record.path("datasourceId").asText().isBlank());
            assertFalse(record.path("datatypeId").asText().isBlank());
        }
    }
}
