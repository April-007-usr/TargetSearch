package com.targetsearch.tools;

import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/** 提供给模型的工具契约，不包含密钥、执行器或网络实现。parameters为JSON Schema对象。 */
public record ModelToolDefinition(String name, String description, JsonNode parameters) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public ModelToolDefinition {
        Objects.requireNonNull(name, "工具名称不能为空");
        Objects.requireNonNull(description, "工具描述不能为空");
        Objects.requireNonNull(parameters, "参数Schema不能为空");
        if (!name.matches("[a-z][a-z0-9_]{0,63}")) throw new IllegalArgumentException("工具名称应为不超过64字符的小写字母、数字或下划线");
        if (description.isBlank()) throw new IllegalArgumentException("工具描述不能为空白");
        if (!parameters.isObject() || !"object".equals(parameters.path("type").asText())
                || !parameters.path("properties").isObject() || !parameters.path("required").isArray()
                || !parameters.path("additionalProperties").isBoolean() || parameters.path("additionalProperties").asBoolean()) {
            throw new IllegalArgumentException("参数Schema必须声明object、properties、required及additionalProperties=false");
        }
        Set<String> required = new HashSet<>();
        for (JsonNode field : parameters.path("required")) {
            if (!field.isString() || !parameters.path("properties").has(field.asText()) || !required.add(field.asText()))
                throw new IllegalArgumentException("required必须唯一且对应已声明的参数");
        }
        parameters = parameters.deepCopy();
    }

    /** 调用方拿到Schema副本，不会修改共享目录中已发布的定义。 */
    @Override public JsonNode parameters() { return parameters.deepCopy(); }

    /** 标准function calling包装；parameters保留为JSON对象，不是嵌套的JSON字符串。 */
    public ObjectNode toFunctionTool() {
        ObjectNode tool = JSON.createObjectNode().put("type", "function");
        tool.putObject("function").put("name", name).put("description", description).set("parameters", parameters.deepCopy());
        return tool;
    }

    /** 转为Spring AI元数据；实际调用时仍需绑定ToolCallback执行逻辑。 */
    public ToolDefinition toSpringAiDefinition() {
        return ToolDefinition.builder().name(name).description(description)
                .inputSchema(JSON.writeValueAsString(parameters)).build();
    }
}
