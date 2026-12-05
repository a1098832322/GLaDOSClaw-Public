package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.config.DesktopModelRoutingConfig;

/**
 * Request-scoped model preference for one top-level chat turn.
 *
 * <p>选择模型只改变本轮执行使用的模型定义，不会写回 {@code config.json}，
 * 因此环境默认模型、其他会话以及子代理默认模型都不受影响。</p>
 *
 * <p>只接受请求体中的 {@code modelSelection.model} 对象字段：顶层 {@code model}
 * 在聊天请求里容易被其他用途占用，不做同名回退，避免误解析。</p>
 */
public record ModelSelection(String model, String imageModel, DesktopModelRoutingConfig desktopRouting) {

    public ModelSelection {
        model = model == null ? null : model.trim();
        imageModel = imageModel == null || imageModel.isBlank() ? null : imageModel.trim();
        desktopRouting = desktopRouting == null ? null : desktopRouting.copy();
    }

    /** 兼容旧调用方：只覆盖对话模型。 */
    public ModelSelection(String model) {
        this(model, null, null);
    }

    public ModelSelection(String model, String imageModel) {
        this(model, imageModel, null);
    }

    /**
     * Parses the optional web request object.
     *
     * <p>缺失、非对象、或模型名为空时返回 {@code null}，让调用方沿用环境默认模型；
     * 类型错误则抛出 {@link IllegalArgumentException} 由上层转 400，而不是静默回退。
     * {@code imageModel} 为可选字段（生图模型点名，见 generate_image 工具）。</p>
     */
    public static ModelSelection fromJson(JsonNode body) {
        if (body == null) return null;
        JsonNode selection = body.get("modelSelection");
        if (selection != null && !selection.isNull() && !selection.isObject()) return null;

        JsonNode modelNode = selection == null || selection.isNull() ? null : selection.get("model");
        JsonNode imageModelNode = selection == null || selection.isNull() ? null : selection.get("imageModel");
        boolean hasImageModel = imageModelNode != null && !imageModelNode.isNull() && imageModelNode.isTextual()
                && !imageModelNode.asText().isBlank();
        DesktopModelRoutingConfig routing = parseRouting(body.get("desktopRouting"));
        if ((modelNode == null || modelNode.isNull()) && !hasImageModel && routing == null) return null;

        String model = null;
        if (modelNode != null && !modelNode.isNull()) {
            if (!modelNode.isTextual()) {
                throw new IllegalArgumentException("modelSelection.model 必须是字符串");
            }
            model = modelNode.asText().trim();
        }
        String imageModel = hasImageModel ? imageModelNode.asText().trim() : null;
        if ((model == null || model.isBlank()) && imageModel == null && routing == null) return null;
        return new ModelSelection(model, imageModel, routing);
    }

    private static DesktopModelRoutingConfig parseRouting(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) throw new IllegalArgumentException("desktopRouting 必须是对象");
        try {
            DesktopModelRoutingConfig routing = new com.fasterxml.jackson.databind.ObjectMapper()
                    .treeToValue(node, DesktopModelRoutingConfig.class);
            String validationError = routing.validationError();
            if (validationError != null) throw new IllegalArgumentException(validationError);
            return routing;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("desktopRouting 配置格式不正确");
        }
    }
}
