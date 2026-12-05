package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.BuiltinModelProfiles;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 推荐兜底：内置配置表 → 诚实未知。
 *
 * <p>兜底输出必须能被前端同一套校验接受（字段类型、档位约束一致），否则前端会把
 * 一次正常兜底当成"推荐格式无效"。这里逐条把内置表转成响应再过校验器。</p>
 */
class PromptOptimizeHandlerRecommendFallbackTest {

    @Test
    @DisplayName("每条内置配置都能转成前端可消费的推荐响应")
    void everyBuiltinProfileProducesValidResponse() {
        for (BuiltinModelProfiles.Profile profile : BuiltinModelProfiles.all()) {
            ObjectNode node = PromptOptimizeHandler.builtinRecommendation(profile.id(), null, "模型未返回可用内容");
            ObjectNode validated = PromptOptimizeHandler.validateThinkingRecommendation(node.toString());
            assertEquals("builtin", validated.path("source").asText());
            assertEquals(profile.id(), validated.path("matchedProfile").asText());
        }
    }

    @Test
    @DisplayName("命中内置表时给出可应用参数，并在说明里交代来源")
    void knownModelReturnsApplicableParameters() {
        ObjectNode node = PromptOptimizeHandler.builtinRecommendation(
                "gpt-5.2", null, "优化模型未返回任何文案");
        assertTrue(node.path("certain").asBoolean());
        assertEquals("reasoning_effort", node.path("thinkingProtocol").asText());
        assertEquals(400_000, node.path("maxContextSize").asInt());
        assertEquals(128_000, node.path("maxOutputTokens").asInt());
        assertTrue(node.path("supportsVision").asBoolean());
        assertTrue(node.path("explanation").asText().contains("内置配置表"));
        assertTrue(node.path("explanation").asText().contains("模型未返回任何文案"));
    }

    @Test
    @DisplayName("输出上限没有可核实数字时返回 null 并说明未收录，不拿上下文顶替")
    void missingOutputLimitIsHonestlyNull() {
        ObjectNode node = PromptOptimizeHandler.builtinRecommendation(
                "kimi-k2.6", null, "模型未返回任何文案");
        assertEquals("builtin", node.path("source").asText());
        assertTrue(node.has("maxOutputTokens"));
        assertTrue(node.get("maxOutputTokens").isNull());
        assertTrue(node.path("explanation").asText().contains("最大输出 Token 未收录"));
    }

    @Test
    @DisplayName("内置值为准，AI 只补内置表缺失的字段（不覆盖已核实数据）")
    void builtinWinsAndAiOnlyFillsGaps() {
        ObjectNode ai = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
        ai.put("certain", false);
        ai.put("maxContextSize", 131_072);
        ai.put("supportsVision", true);
        ObjectNode node = PromptOptimizeHandler.builtinRecommendation("qwen3-max", ai, null);
        assertEquals("builtin", node.path("source").asText());
        assertEquals(256_000, node.path("maxContextSize").asInt());
        assertTrue(node.path("supportsVision").asBoolean());
    }

    @Test
    @DisplayName("内置表查不到时，AI 给出的上下文/输出上限/识图仍然保留，不整份丢弃")
    void unknownModelKeepsPartialAiEvidence() {
        ObjectNode ai = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
        ai.put("certain", false);
        ai.put("maxContextSize", 200_000);
        ai.put("maxOutputTokens", 65_536);
        ai.put("supportsVision", false);
        ObjectNode node = PromptOptimizeHandler.builtinRecommendation(
                "acme-super-model-9", ai, null);
        assertTrue(node.path("unknown").asBoolean());
        assertEquals(200_000, node.path("maxContextSize").asInt());
        assertEquals(65_536, node.path("maxOutputTokens").asInt());
        assertTrue(node.has("supportsVision"));
        assertFalse(node.get("supportsVision").isNull());
        assertFalse(node.get("supportsVision").asBoolean());
    }

    @Test
    @DisplayName("查不到就诚实说查不到，并提示手动输入")
    void unknownModelTellsTheTruth() {
        ObjectNode node = PromptOptimizeHandler.builtinRecommendation(
                "acme-super-model-9", null, "未找到可用的联网搜索结果");
        assertEquals("none", node.path("source").asText());
        assertTrue(node.path("unknown").asBoolean());
        assertFalse(node.path("certain").asBoolean());
        String explanation = node.path("explanation").asText();
        assertTrue(explanation.contains("查不到"));
        assertTrue(explanation.contains("请手动填写"));
        assertTrue(explanation.contains("未找到可用的联网搜索结果"));
        assertTrue(node.get("maxOutputTokens").isNull(), "查不到输出上限时必须是 null，不能编一个数");
        assertNotNull(node.get("suggestions"));
    }
}
