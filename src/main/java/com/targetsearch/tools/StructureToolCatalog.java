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

/** 第三步的工具定义目录；定义与执行分开，目录不会自动向任何Agent注册工具。 */
@Component
public class StructureToolCatalog {
    public static final String SEARCH_EXPERIMENTAL_STRUCTURES = "search_experimental_structures";
    public static final String GET_PDB_DETAILS = "get_pdb_details";
    public static final String FIND_PREDICTED_MODELS = "find_predicted_models";
    public static final String SEARCH_HOMOLOG_STRUCTURES = "search_homolog_structures";
    public static final String SEARCH_STRUCTURE_SOURCES = "search_structure_sources";
    public static final String READ_STRUCTURE_SOURCE = "read_structure_source";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Map<String, ModelToolDefinition> definitions;

    public StructureToolCatalog(@Value("classpath:tools/structure-tools.json") Resource resource) throws IOException {
        JsonNode root = JSON.readTree(resource.getContentAsString(StandardCharsets.UTF_8));
        if (!root.isArray() || root.isEmpty()) throw new IllegalArgumentException("结构工具目录必须是非空JSON数组");
        Map<String, ModelToolDefinition> loaded = new LinkedHashMap<>();
        for (JsonNode item : root) {
            if (!item.isObject() || !item.path("name").isString() || !item.path("description").isString() || !item.has("parameters"))
                throw new IllegalArgumentException("工具定义必须包含name、description和parameters");
            ModelToolDefinition definition = new ModelToolDefinition(item.path("name").asText(),
                    item.path("description").asText(), item.path("parameters"));
            if (loaded.putIfAbsent(definition.name(), definition) != null) throw new IllegalArgumentException("工具目录存在重名工具：" + definition.name());
        }
        definitions = Collections.unmodifiableMap(loaded);
    }

    public List<ModelToolDefinition> definitions() { return List.copyOf(definitions.values()); }

    public ModelToolDefinition require(String name) {
        ModelToolDefinition definition = definitions.get(name);
        if (definition == null) throw new IllegalArgumentException("未定义的结构工具：" + name);
        return definition;
    }

    /** 由调用方显式选择已绑定实现的工具；去重后保持输入顺序，不隐式启用整个目录。 */
    public List<ModelToolDefinition> select(Collection<String> names) {
        Objects.requireNonNull(names, "工具名称集合不能为空");
        return new LinkedHashSet<>(names).stream().map(this::require).toList();
    }

    public ArrayNode functionTools(Collection<String> names) {
        ArrayNode result = JSON.createArrayNode();
        select(names).forEach(definition -> result.add(definition.toFunctionTool()));
        return result;
    }
}
