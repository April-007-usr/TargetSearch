package com.targetsearch.tools;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BiologyToolCatalogTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private BiologyToolCatalog catalog() throws Exception { return new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")); }

    @Test void exposesOnlyTwoImplementedToolsWithCorrectBoundsAndNoConnectionOrIdentityArguments() throws Exception {
        var catalog = catalog();
        assertEquals(List.of("search_pubmed", "get_pubmed_details", "search_biology_sources", "read_biology_source"), catalog.definitions().stream().map(ModelToolDefinition::name).toList());
        var search = catalog.require("search_pubmed").parameters();
        assertEquals(150, search.path("properties").path("query").path("maxLength").asInt());
        assertEquals(50, search.path("properties").path("maxResults").path("maximum").asInt());
        var ids = catalog.require("get_pubmed_details").parameters().path("properties").path("pmids");
        assertEquals("array", ids.path("type").asText()); assertEquals(10, ids.path("maxItems").asInt());
        assertTrue(ids.path("uniqueItems").asBoolean());
        for (var definition : catalog.definitions()) {
            assertFalse(definition.description().isBlank()); assertFalse(definition.parameters().path("additionalProperties").asBoolean());
            for (String field : List.of("endpoint", "apiKey", "geneSymbol", "uniprotAccession"))
                assertFalse(definition.parameters().path("properties").has(field));
        }
    }

    @Test void exportsExplicitFunctionSelectionAndSpringMetadataWithoutStringifyingTheSchema() throws Exception {
        var catalog = catalog();
        var tools = catalog.functionTools(List.of("get_pubmed_details", "search_pubmed", "get_pubmed_details"));
        assertEquals(2, tools.size()); assertTrue(tools.get(0).path("function").path("parameters").isObject());
        assertEquals("get_pubmed_details", tools.get(0).path("function").path("name").asText());
        assertTrue(catalog.functionTools(List.of()).isEmpty());
        var definition = catalog.require("search_pubmed");
        assertEquals(definition.parameters(), json.readTree(definition.toSpringAiDefinition().inputSchema()));
        ((ObjectNode) definition.parameters()).remove("properties"); assertTrue(definition.parameters().has("properties"));
        assertThrows(IllegalArgumentException.class, () -> catalog.require("web_search"));
    }

    @Test void rejectsMissingMalformedAndDuplicateCatalogEntries() throws Exception {
        for (String value : List.of("null", "{}", "[]", "[{}]", "[{\"name\":\"search_pubmed\",\"description\":\"x\"}]"))
            assertThrows(IllegalArgumentException.class, () -> new BiologyToolCatalog(new ByteArrayResource(value.getBytes(StandardCharsets.UTF_8))));
        String entry = json.writeValueAsString(catalog().require("search_pubmed"));
        assertThrows(IllegalArgumentException.class, () -> new BiologyToolCatalog(new ByteArrayResource(("[" + entry + "," + entry + "]").getBytes(StandardCharsets.UTF_8))));
    }
}
