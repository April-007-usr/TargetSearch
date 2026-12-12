package com.targetsearch.tools;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 第二步的名称、描述与JSON Schema目录；不注册全局ToolCallback。 */
@Component
public class BiologyToolCatalog {
    public static final String SEARCH_PUBMED = "search_pubmed";
    public static final String GET_PUBMED_DETAILS = "get_pubmed_details";
    public static final String SEARCH_BIOLOGY_SOURCES = "search_biology_sources";
    public static final String READ_BIOLOGY_SOURCE = "read_biology_source";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Map<String, ModelToolDefinition> definitions;

    public BiologyToolCatalog(@Value("classpath:tools/biology-tools.json") Resource resource) throws IOException {
        JsonNode root = JSON.readTree(resource.getContentAsString(StandardCharsets.UTF_8));
        if (root == null || !root.isArray() || root.isEmpty()) throw new IllegalArgumentException("生物学工具目录须为非空JSON数组");
        Map<String, ModelToolDefinition> loaded = new LinkedHashMap<>();
        for (JsonNode item : root) {
            if (!item.isObject() || !item.path("name").isString() || !item.path("description").isString() || !item.has("parameters"))
                throw new IllegalArgumentException("工具定义须包含name、description和parameters");
            ModelToolDefinition definition = new ModelToolDefinition(item.path("name").asText(), item.path("description").asText(), item.path("parameters"));
            if (loaded.putIfAbsent(definition.name(), definition) != null) throw new IllegalArgumentException("生物学工具名称重复");
        }
        if (!loaded.keySet().containsAll(List.of(SEARCH_PUBMED, GET_PUBMED_DETAILS)))
            throw new IllegalArgumentException("生物学工具目录缺少已实现工具的定义");
        definitions = Collections.unmodifiableMap(loaded);
    }

    public List<ModelToolDefinition> definitions() { return List.copyOf(definitions.values()); }
    public ModelToolDefinition require(String name) {
        ModelToolDefinition definition = definitions.get(name);
        if (definition == null) throw new IllegalArgumentException("未定义的生物学工具");
        return definition;
    }
    public List<ModelToolDefinition> select(Collection<String> names) {
        return new LinkedHashSet<>(Objects.requireNonNull(names)).stream().map(this::require).toList();
    }
    public ArrayNode functionTools(Collection<String> names) {
        ArrayNode result = JSON.createArrayNode();
        select(names).forEach(definition -> result.add(definition.toFunctionTool()));
        return result;
    }
}
