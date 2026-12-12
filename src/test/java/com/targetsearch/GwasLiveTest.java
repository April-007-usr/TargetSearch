package com.targetsearch;

import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 显式启用才访问官方 GWAS API，不访问模型或使用密钥。 */
@EnabledIfSystemProperty(named = "research.gwas.live", matches = "true")
class GwasLiveTest {
    @Test void queriesOfficialMappedGeneEndpoint() throws Exception {
        CollectionProperties config = new CollectionProperties();
        config.setMaxPages(2);
        IdentitySourceClients sources = new IdentitySourceClients(new OfficialApiHttpClient(config), config);
        Identity identity = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606, "Homo sapiens", true, List.of());
        SourceResult result = sources.collect("gwas", identity);
        String output = System.getProperty("research.gwas.snapshot.output");
        if (output != null) Files.writeString(Path.of(output), JsonMapper.builder().build().writeValueAsString(result));
        System.out.printf("GWAS status=%s collected=%d total=%d complete=%s requests=%d limitations=%s%n",
                result.status(), result.records().size(), result.total(), result.complete(), result.requests().size(), result.limitations());
        assertNotEquals(SourceStatus.FAILED, result.status(), result.limitations().toString());
        assertTrue(result.complete());
        for (var row : result.records()) assertTrue(row.path("mapped_genes").toString().contains("MRGPRX2"));
        assertEquals(200, result.requests().get(result.requests().size() - 1).httpStatus());
    }
}
