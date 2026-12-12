package com.targetsearch.tools;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class StructureToolCatalogTest {
    private final JsonMapper json = JsonMapper.builder().build();

    private StructureToolCatalog catalog() throws Exception {
        return new StructureToolCatalog(new ClassPathResource("tools/structure-tools.json"));
    }

    @Test void loadsSixUniqueDefinitionsAndAllRequiredFieldsReferenceDeclaredProperties() throws Exception {
        List<ModelToolDefinition> definitions = catalog().definitions();
        assertEquals(List.of("search_experimental_structures", "get_pdb_details", "find_predicted_models",
                "search_homolog_structures", "search_structure_sources", "read_structure_source"),
                definitions.stream().map(ModelToolDefinition::name).toList());
        assertEquals(6, definitions.stream().map(ModelToolDefinition::name).distinct().count());
        assertThrows(UnsupportedOperationException.class, () -> definitions.clear());
        for (ModelToolDefinition definition : definitions) {
            assertFalse(definition.description().isBlank());
            assertEquals("object", definition.parameters().path("type").asText());
            assertFalse(definition.parameters().path("additionalProperties").asBoolean());
            for (var field : definition.parameters().path("required"))
                assertTrue(definition.parameters().path("properties").has(field.asText()));
        }
    }

    @Test void exportsExplicitSelectionAsFunctionToolsWithObjectSchemaAndStableOrder() throws Exception {
        var tools = catalog().functionTools(List.of(StructureToolCatalog.READ_STRUCTURE_SOURCE,
                StructureToolCatalog.SEARCH_STRUCTURE_SOURCES, StructureToolCatalog.READ_STRUCTURE_SOURCE));
        assertEquals(2, tools.size());
        assertEquals("function", tools.get(0).path("type").asText());
        assertEquals("read_structure_source", tools.get(0).path("function").path("name").asText());
        assertEquals("search_structure_sources", tools.get(1).path("function").path("name").asText());
        assertTrue(tools.get(0).path("function").path("parameters").isObject(), "Schema不能被编码为JSON字符串");
        assertEquals(0, catalog().functionTools(List.of()).size(), "没有显式启用工具时不默认暴露整个目录");
    }

    @Test void convertsToSpringAiWithoutLosingParameterSchema() throws Exception {
        ModelToolDefinition definition = catalog().require(StructureToolCatalog.FIND_PREDICTED_MODELS);
        var spring = definition.toSpringAiDefinition();
        assertEquals(definition.name(), spring.name());
        assertEquals(definition.description(), spring.description());
        assertEquals(definition.parameters(), json.readTree(spring.inputSchema()));
        assertEquals(List.of("alphafold", "esm"), definition.parameters().path("properties").path("provider")
                .path("enum").valueStream().map(value -> value.asText()).toList());
    }

    @Test void protectsSharedSchemaFromMutationsThroughConstructorAccessorAndExport() throws Exception {
        ModelToolDefinition original = catalog().require(StructureToolCatalog.SEARCH_STRUCTURE_SOURCES);
        ObjectNode schema = (ObjectNode) original.parameters();
        ModelToolDefinition copy = new ModelToolDefinition(original.name(), original.description(), schema);
        schema.remove("properties");
        assertTrue(copy.parameters().has("properties"));
        ((ObjectNode) copy.parameters()).remove("properties");
        assertTrue(copy.parameters().has("properties"));
        ((ObjectNode) copy.toFunctionTool().path("function").path("parameters")).remove("properties");
        assertTrue(copy.parameters().has("properties"));
    }

    @Test void rejectsUnknownNamesInsteadOfSilentlyChangingEnabledTools() throws Exception {
        StructureToolCatalog catalog = catalog();
        assertThrows(IllegalArgumentException.class, () -> catalog.require("unknown"));
        assertThrows(IllegalArgumentException.class, () -> catalog.select(List.of("get_pdb_details", "unknown")));
        assertEquals(6, catalog.definitions().size());
    }

    @Test void rejectsInvalidMetadataAndUndefinedOrDuplicateRequiredParameters() throws Exception {
        ObjectNode schema = (ObjectNode) catalog().require(StructureToolCatalog.GET_PDB_DETAILS).parameters();
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("invalid name", "说明", schema));
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("valid", " ", schema));
        ObjectNode missing = schema.deepCopy(); missing.remove("required");
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("valid", "说明", missing));
        ObjectNode unknown = schema.deepCopy(); unknown.putArray("required").add("missing");
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("valid", "说明", unknown));
        ObjectNode repeated = schema.deepCopy(); repeated.putArray("required").add("pdbId").add("pdbId");
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("valid", "说明", repeated));
        ObjectNode permissive = schema.deepCopy(); permissive.put("additionalProperties", true);
        assertThrows(IllegalArgumentException.class, () -> new ModelToolDefinition("valid", "说明", permissive));
    }

    @Test void rejectsMalformedOrDuplicateCatalogEntriesAtLoadTime() throws Exception {
        for (String invalid : List.of("{}", "[]", "[{}]", "[{\"name\":1,\"description\":\"说明\",\"parameters\":{}}]")) {
            assertThrows(IllegalArgumentException.class, () -> new StructureToolCatalog(resource(invalid)));
        }
        String entry = json.writeValueAsString(catalog().require(StructureToolCatalog.GET_PDB_DETAILS));
        assertThrows(IllegalArgumentException.class, () -> new StructureToolCatalog(resource("[" + entry + "," + entry + "]")));
    }

    @Test void accessionAndPdbPatternsMatchExistingClientIdentifierForms() throws Exception {
        var catalog = catalog();
        for (String name : List.of(StructureToolCatalog.SEARCH_EXPERIMENTAL_STRUCTURES,
                StructureToolCatalog.FIND_PREDICTED_MODELS, StructureToolCatalog.SEARCH_HOMOLOG_STRUCTURES)) {
            Pattern pattern = Pattern.compile(catalog.require(name).parameters().path("properties").path("uniprotAccession").path("pattern").asText());
            assertTrue(pattern.matcher("Q96LB1").matches());
            assertTrue(pattern.matcher("A0A024RBG1").matches());
            assertFalse(pattern.matcher("MRGPRX2").matches());
            assertFalse(pattern.matcher("Q96LB1 OR *").matches());
        }
        Pattern pdb = Pattern.compile(catalog.require(StructureToolCatalog.GET_PDB_DETAILS).parameters()
                .path("properties").path("pdbId").path("pattern").asText());
        for (String valid : List.of("7VV6", "7vv6", "PDB_00007VV6", "pdb_1000axyz")) assertTrue(pdb.matcher(valid).matches());
        for (String invalid : List.of("AF-Q96LB1-F1", "../7vv6", "7VV6_1", "https://example.org")) assertFalse(pdb.matcher(invalid).matches());
    }

    @Test void searchAndReadSchemasSpecifyBoundsWithoutExposingConnectionCredentials() throws Exception {
        var catalog = catalog();
        var search = catalog.require(StructureToolCatalog.SEARCH_STRUCTURE_SOURCES).parameters().path("properties");
        assertEquals(500, search.path("query").path("maxLength").asInt());
        assertEquals(10, search.path("maxResults").path("maximum").asInt());
        var read = catalog.require(StructureToolCatalog.READ_STRUCTURE_SOURCE).parameters().path("properties");
        assertEquals("^https?://", read.path("url").path("pattern").asText());
        assertEquals(20000, read.path("maxCharacters").path("maximum").asInt());
        for (ModelToolDefinition definition : catalog.definitions()) {
            for (String privateField : List.of("apiKey", "authorization", "endpoint", "mcpUrl", "password"))
                assertFalse(definition.parameters().path("properties").has(privateField));
        }
    }

    private ByteArrayResource resource(String text) { return new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8)); }
}
