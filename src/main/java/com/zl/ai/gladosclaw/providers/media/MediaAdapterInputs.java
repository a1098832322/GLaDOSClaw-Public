package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.zl.ai.gladosclaw.providers.*;

import java.util.*;

/** Canonical values used by UI, HTTP templates, workflow bindings and code adapters. */
public final class MediaAdapterInputs {
    public static final Set<String> ROLES = Set.of("referenceImages", "firstFrame", "lastFrame", "referenceVideo", "referenceAudio", "video", "file", "link", "mask");
    private MediaAdapterInputs() {}

    public static ObjectNode image(ImageGenerationRequest request) {
        ObjectNode input = MediaAdapterCatalog.JSON.createObjectNode();
        put(input, "prompt", request.getPrompt()); put(input, "size", request.getSize());
        put(input, "count", request.getCount()); put(input, "negativePrompt", request.getNegativePrompt());
        put(input, "seed", request.getSeed()); put(input, "watermark", request.getWatermark());
        put(input, "promptExtend", request.getPromptExtend()); put(input, "promptExtendMode", request.getPromptExtendMode());
        put(input, "enableThinking", request.getEnableThinking());
        input.put("task", request.isImageToImage() ? "i2i" : "t2i");
        if (request.getReferenceImages() != null && !request.getReferenceImages().isEmpty()) {
            ArrayNode refs = input.putArray("referenceImages");
            for (var image : request.getReferenceImages()) refs.add(image.hasBase64() ? image.toDataUrl() : image.getUrl());
        }
        if (request.getMaskImage() != null) input.putArray("mask").add(request.getMaskImage().hasBase64() ? request.getMaskImage().toDataUrl() : request.getMaskImage().getUrl());
        extras(input, request.getOptions());
        return input;
    }

    public static ObjectNode video(VideoGenerationRequest request) {
        ObjectNode input = MediaAdapterCatalog.JSON.createObjectNode();
        put(input, "prompt", request.getPrompt()); put(input, "resolution", request.getResolution());
        put(input, "ratio", request.getRatio()); put(input, "duration", request.getDuration());
        put(input, "seed", request.getSeed()); put(input, "watermark", request.getWatermark()); put(input, "audio", request.getAudio()); put(input, "promptExtend", request.getPromptExtend());
        input.put("task", request.capability());
        for (var media : request.getMedia()) {
            if (media.getKind() == null) throw new IllegalArgumentException("素材必须声明角色");
            String role = switch (media.getKind()) {
                case FIRST_FRAME -> "firstFrame"; case LAST_FRAME -> "lastFrame";
                case REFERENCE_IMAGE -> "referenceImages"; case REFERENCE_VIDEO -> "referenceVideo";
                case REFERENCE_AUDIO -> "referenceAudio"; case VIDEO -> "video";
                case FILE -> "file"; case LINK -> "link";
            };
            String value = media.hasBase64() ? media.toDataUrl() : media.hasUrl() ? media.getUrl() : media.getText();
            input.withArray(role).add(value);
        }
        extras(input, request.getOptions());
        return input;
    }

    private static void extras(ObjectNode input, Map<String, Object> options) {
        if (options == null) return;
        for (var entry : options.entrySet()) {
            MediaAdapterCatalog.require(!input.has(entry.getKey()) && !ROLES.contains(entry.getKey()) && !"task".equals(entry.getKey()), "扩展参数不得覆盖标准输入：" + entry.getKey());
            put(input, entry.getKey(), entry.getValue());
        }
    }

    private static void put(ObjectNode node, String key, Object value) { if (value != null) node.set(key, MediaAdapterCatalog.JSON.valueToTree(value)); }

    public static ObjectNode validate(MediaAdapterPack.Operation op, ObjectNode supplied) {
        ObjectNode input = supplied.deepCopy();
        MediaAdapterCatalog.require(op.getTasks().contains(input.path("task").asText()), "所选操作不支持该生成任务");
        var fields = input.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!"task".equals(key) && !ROLES.contains(key)) MediaAdapterCatalog.require(op.getParameters().containsKey(key), "该操作不支持参数：" + key);
        }
        for (var entry : op.getParameters().entrySet()) {
            var p = entry.getValue(); String key = entry.getKey();
            if (!input.hasNonNull(key) && p.getDefaultValue() != null && !p.getDefaultValue().isNull()) input.set(key, p.getDefaultValue().deepCopy());
            MediaAdapterCatalog.require(!p.isRequired() || input.hasNonNull(key), "缺少必填参数：" + key);
            if (input.hasNonNull(key)) validateParameter(key, p, input.get(key));
        }
        for (String role : ROLES) {
            int count = input.has(role) ? input.get(role).size() : 0;
            var limit = op.getInputs().get(role);
            MediaAdapterCatalog.require(count == 0 || limit != null, "该操作不支持素材：" + role);
            if (limit == null) continue;
            MediaAdapterCatalog.require(count >= limit.getMin() && count <= limit.getMax(), role + " 数量须在 " + limit.getMin() + "~" + limit.getMax() + " 之间");
            for (JsonNode media : input.path(role)) {
                MediaAdapterCatalog.require(media.isTextual() && !media.asText().isBlank(), role + " 素材不能为空");
                if (media.asText().startsWith("data:")) {
                    String data = media.asText(); int split = data.indexOf(";base64,");
                    MediaAdapterCatalog.require(split > 5, "素材必须为 base64 data URL");
                    String mime = data.substring(5, split);
                    MediaAdapterCatalog.require(limit.getMimeTypes().isEmpty() || limit.getMimeTypes().contains(mime), role + " 素材类型不受支持");
                    MediaAdapterCatalog.require((long) (data.length() - split - 8) * 3 / 4 <= limit.getMaxBytes() + 2, role + " 素材超过大小上限");
                }
            }
        }
        for (var group : op.getExclusiveInputs()) {
            long present = group.stream().filter(role -> input.has(role) && !input.get(role).isEmpty()).count();
            MediaAdapterCatalog.require(present <= 1, "这些素材不可同时使用：" + String.join("、", group));
        }
        return input;
    }

    static void validateParameter(String key, MediaAdapterPack.Parameter p, JsonNode value) {
        boolean valid = switch (p.getType()) {
            case "integer" -> value.isIntegralNumber(); case "number" -> value.isNumber() && Double.isFinite(value.asDouble());
            case "boolean" -> value.isBoolean(); case "enum" -> p.getValues().contains(value);
            default -> value.isTextual();
        };
        MediaAdapterCatalog.require(valid, key + " 类型或选项无效");
        if (value.isNumber()) MediaAdapterCatalog.require((p.getMin() == null || value.asDouble() >= p.getMin()) && (p.getMax() == null || value.asDouble() <= p.getMax()), key + " 超出允许范围");
        if (value.isTextual()) MediaAdapterCatalog.require(p.getMaxLength() == null || value.asText().length() <= p.getMaxLength(), key + " 超出长度上限");
    }
}
