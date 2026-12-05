package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.zl.ai.gladosclaw.providers.imagetask.JsonFieldPath;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Typed placeholders. No eval, shell expansion or string-to-JSON concatenation. */
public final class MediaTemplate {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^{}]+)}");
    private MediaTemplate() {}

    public static void validate(String text) {
        if (text == null) throw new IllegalArgumentException("模板不能为空");
        var matcher = VARIABLE.matcher(text);
        while (matcher.find()) {
            String expression = matcher.group(1);
            String[] parts = expression.split("\\|", -1);
            JsonFieldPath.parse("$." + parts[0]);
            if (!parts[0].matches("(?:input|steps|task|workflow|model|requestId|output)(?:[.\\[].*)?"))
                throw new IllegalArgumentException("模板只能引用 input / steps / task / workflow / model / requestId");
            if (parts.length > 2 || (parts.length == 2 && !parts[1].matches("(?:multiply:-?[0-9.]+|base64|json)")))
                throw new IllegalArgumentException("不支持的模板转换：" + expression);
        }
        if (VARIABLE.matcher(text).replaceAll("").contains("${")) throw new IllegalArgumentException("模板占位符不完整");
    }

    public static void validateTree(JsonNode node) {
        if (node == null) return;
        if (node.isTextual()) validate(node.asText());
        else if (node.isContainerNode()) node.forEach(MediaTemplate::validateTree);
    }

    public static JsonNode render(JsonNode template, JsonNode context) {
        if (template == null) return NullNode.instance;
        if (template.isObject()) {
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            template.fields().forEachRemaining(e -> { var value = render(e.getValue(), context); if (!value.isMissingNode()) result.set(e.getKey(), value); });
            return result;
        }
        if (template.isArray()) {
            ArrayNode result = JsonNodeFactory.instance.arrayNode();
            template.forEach(n -> { var value = render(n, context); if (!value.isMissingNode()) result.add(value); });
            return result;
        }
        if (!template.isTextual()) return template.deepCopy();
        String text = template.asText();
        var matcher = VARIABLE.matcher(text);
        if (matcher.matches()) return resolve(matcher.group(1), context).deepCopy();
        return TextNode.valueOf(text(text, context, false));
    }

    public static String text(String template, JsonNode context, boolean encode) {
        var matcher = VARIABLE.matcher(template);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            var value = resolve(matcher.group(1), context);
            if (value.isMissingNode() || value.isNull() || value.isContainerNode()) throw new IllegalArgumentException("模板引用缺失或不是标量：" + matcher.group(1));
            String replacement = value.asText();
            if (encode) replacement = URLEncoder.encode(replacement, StandardCharsets.UTF_8).replace("+", "%20");
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static JsonNode resolve(String expression, JsonNode context) {
        String[] parts = expression.split("\\|", -1);
        JsonNode value = JsonFieldPath.parse("$." + parts[0]).resolve(context);
        if (parts.length == 1 || value.isMissingNode() || value.isNull()) return value;
        if (parts[1].startsWith("multiply:")) {
            if (!value.isNumber()) throw new IllegalArgumentException("multiply 只适用于数字");
            double multiplied = value.asDouble() * Double.parseDouble(parts[1].substring(9));
            if (!Double.isFinite(multiplied)) throw new IllegalArgumentException("转换结果必须为有限数");
            return multiplied == Math.rint(multiplied) ? LongNode.valueOf((long) multiplied) : DoubleNode.valueOf(multiplied);
        }
        if ("base64".equals(parts[1])) {
            String data = value.asText(); int separator = data.indexOf(";base64,");
            if (!data.startsWith("data:") || separator < 0) throw new IllegalArgumentException("base64 转换需要 data URL");
            return TextNode.valueOf(data.substring(separator + 8));
        }
        return TextNode.valueOf(value.toString());
    }
}
