package com.zkry.ai.adapter.springai;

import com.zkry.ai.tool.AiTool;
import com.zkry.ai.tool.AiToolParam;
import com.zkry.common.json.utils.JsonUtils;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.support.ToolCallbacks;
import tools.jackson.databind.JsonNode;

/**
 * 将框架无关的 {@link AiTool} / {@link AiToolParam} Java 对象桥接为 Spring AI {@link ToolCallback} 列表。
 *
 * <p>同时向后兼容仍标注 Spring AI {@link Tool} 的遗留工具对象（仅限适配层内部）。
 */
public final class AiToolCallbackBridge {

    private AiToolCallbackBridge() {
    }

    public static List<ToolCallback> toCallbacks(Object... toolObjects) {
        List<ToolCallback> callbacks = new ArrayList<>();
        if (toolObjects == null || toolObjects.length == 0) {
            return callbacks;
        }
        for (Object toolObject : toolObjects) {
            if (toolObject == null) {
                continue;
            }
            if (toolObject instanceof ToolCallback direct) {
                callbacks.add(direct);
                continue;
            }
            int addedAiTools = 0;
            for (Method method : toolObject.getClass().getMethods()) {
                AiTool aiTool = method.getAnnotation(AiTool.class);
                if (aiTool == null) {
                    continue;
                }
                addedAiTools++;
                callbacks.add(createCallback(toolObject, method, aiTool));
            }
            // 向后兼容遗留 @Tool 标注的工具对象
            if (addedAiTools == 0 && hasSpringAiToolMethod(toolObject.getClass())) {
                ToolCallback[] legacy = ToolCallbacks.from(toolObject);
                if (legacy != null) {
                    callbacks.addAll(List.of(legacy));
                }
            }
        }
        return callbacks;
    }

    private static boolean hasSpringAiToolMethod(Class<?> type) {
        for (Method m : type.getMethods()) {
            if (m.isAnnotationPresent(Tool.class)) {
                return true;
            }
        }
        return false;
    }

    private static ToolCallback createCallback(Object target, Method method, AiTool meta) {
        String toolName = (meta.name() == null || meta.name().isBlank()) ? method.getName() : meta.name().trim();
        String description = meta.description() == null ? "" : meta.description().trim();
        String inputSchema = buildInputSchema(method);
        ToolDefinition definition = DefaultToolDefinition.builder()
            .name(toolName)
            .description(description)
            .inputSchema(inputSchema)
            .build();
        method.setAccessible(true);

        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                try {
                    Object[] args = bindArguments(method, toolInput);
                    Object result = method.invoke(target, args);
                    if (result == null) {
                        return "";
                    }
                    return result instanceof String s ? s : JsonUtils.toJsonString(result);
                } catch (InvocationTargetException ex) {
                    Throwable cause = ex.getTargetException() != null ? ex.getTargetException() : ex;
                    return "工具调用失败：" + cause.getMessage();
                } catch (Exception ex) {
                    return "工具参数解析失败：" + ex.getMessage();
                }
            }
        };
    }

    static String buildInputSchema(Method method) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();

        for (Parameter param : method.getParameters()) {
            AiToolParam paramMeta = param.getAnnotation(AiToolParam.class);
            Map<String, Object> prop = new LinkedHashMap<>();
            prop.put("type", jsonType(param.getType()));
            if (paramMeta != null && !paramMeta.description().isBlank()) {
                prop.put("description", paramMeta.description().trim());
            }
            properties.put(param.getName(), prop);
            if (paramMeta == null || paramMeta.required()) {
                required.add(param.getName());
            }
        }
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return JsonUtils.toJsonString(schema);
    }

    private static String jsonType(Class<?> type) {
        if (type == Integer.class || type == int.class || type == Long.class || type == long.class) {
            return "integer";
        }
        if (type == Double.class || type == double.class || type == Float.class || type == float.class) {
            return "number";
        }
        if (type == Boolean.class || type == boolean.class) {
            return "boolean";
        }
        return "string";
    }

    private static Object[] bindArguments(Method method, String rawJson) {
        Parameter[] params = method.getParameters();
        Object[] args = new Object[params.length];
        JsonNode root = null;
        if (rawJson != null && !rawJson.isBlank()) {
            root = JsonUtils.getObjectMapper().readTree(rawJson);
        }
        for (int i = 0; i < params.length; i++) {
            Parameter param = params[i];
            JsonNode node = root == null ? null : root.get(param.getName());
            args[i] = coerceValue(node, param.getType());
        }
        return args;
    }

    private static Object coerceValue(JsonNode node, Class<?> targetType) {
        boolean missing = node == null || node.isNull();
        if (targetType == String.class) {
            if (missing) {
                return null;
            }
            return node.isString() ? node.asString() : node.toString();
        }
        if (targetType == Integer.class) {
            if (missing) {
                return null;
            }
            if (node.isNumber()) {
                return node.asInt();
            }
            String s = node.asString("").trim();
            return s.isEmpty() ? null : Integer.parseInt(s);
        }
        if (targetType == int.class) {
            return missing ? 0 : node.asInt();
        }
        if (targetType == Long.class) {
            if (missing) {
                return null;
            }
            if (node.isNumber()) {
                return node.asLong();
            }
            String s = node.asString("").trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        }
        if (targetType == long.class) {
            return missing ? 0L : node.asLong();
        }
        if (targetType == Double.class) {
            if (missing) {
                return null;
            }
            if (node.isNumber()) {
                return node.asDouble();
            }
            String s = node.asString("").trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        }
        if (targetType == double.class) {
            return missing ? 0.0d : node.asDouble();
        }
        if (targetType == Boolean.class) {
            if (missing) {
                return null;
            }
            if (node.isBoolean()) {
                return node.asBoolean();
            }
            String s = node.asString("").trim();
            return s.isEmpty() ? null : Boolean.parseBoolean(s);
        }
        if (targetType == boolean.class) {
            return !missing && node.asBoolean();
        }
        if (missing) {
            return null;
        }
        return JsonUtils.getObjectMapper().treeToValue(node, targetType);
    }
}
