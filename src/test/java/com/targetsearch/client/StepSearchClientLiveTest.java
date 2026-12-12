package com.targetsearch.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** 显式启用才执行一次真实搜索；不调用任何聊天模型，密钥只从本地被忽略的.env读取。 */
@EnabledIfSystemProperty(named = "research.stepsearch.live", matches = "true")
class StepSearchClientLiveTest {
    @Test void searchesAndReadsAnActuallyReturnedPublicSource() throws Exception {
        Properties local = new Properties();
        try (var reader = Files.newBufferedReader(Path.of(".env"), StandardCharsets.UTF_8)) { local.load(reader); }
        String key = local.getProperty("STEP_SEARCH_API_KEY", "");
        assertFalse(key.isBlank(), "本地StepSearch密钥尚未配置");
        StepSearchClient client = new StepSearchClient("https://api.stepfun.com/step_plan/v1/mcp/web_search/mcp", key, true, Duration.ofSeconds(30));
        var search = client.search("MRGPRX2 endogenous ligand site:uniprot.org", 2, () -> false);
        System.out.printf("StepSearch live search: status=%s complete=%s payloads=%d requests=%d%n", search.status(), search.complete(), search.records().size(), search.requests().size());
        assertTrue(search.complete(), search.limitations().toString());
        var json = JsonMapper.builder().build();
        Files.writeString(Path.of("target/step-search-live-search.json"), json.writeValueAsString(search), StandardCharsets.UTF_8);
        var urls = search.records().get(0).path("sourceUrls");
        System.out.printf("StepSearch live structured URLs: %d%n", urls.size());
        if (!urls.isEmpty()) {
            var page = client.fetch(urls.get(0).asText(), 8000, () -> false);
            System.out.printf("StepSearch live fetch: status=%s complete=%s payloads=%d requests=%d%n", page.status(), page.complete(), page.records().size(), page.requests().size());
            Files.writeString(Path.of("target/step-search-live-fetch.json"), json.writeValueAsString(page), StandardCharsets.UTF_8);
            assertTrue(page.complete(), page.limitations().toString());
        }
    }
}
