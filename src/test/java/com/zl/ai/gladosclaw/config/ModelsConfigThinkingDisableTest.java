package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code thinking_disable_value} 的三态语义。
 *
 * <p>回归背景：只按字段值判断无法区分"配置里没写"和"配置里写了空串"。前者应当使用
 * 协议默认关闭值，后者表示该模型固定思考、不可关闭。若把两者混为一谈，未配置的模型
 * 会被当成固定思考模型，显式关闭被静默省略并回报 {@code cannot_disable}。</p>
 */
class ModelsConfigThinkingDisableTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ModelsConfig.ModelDefinition route(String json) throws Exception {
        return MAPPER.readValue(json, ModelsConfig.ModelDefinition.class);
    }

    /** 未配置：使用协议默认关闭值（THINKING_OBJECT → disabled）。 */
    @Test
    void missingFieldFallsBackToProtocolDefault() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":true,"
                + "\"thinking_protocol\":\"thinking_object\",\"thinking_levels\":[\"default\"]}");

        assertNull(def.getThinkingDisableValue(), "未配置时原始字段保持为 null");
        assertEquals("disabled", def.resolveThinkingDisableValue());
        assertTrue(def.isThinkingDisableSupported());
    }

    /** 配置为空串：固定思考模型，不可关闭。 */
    @Test
    void explicitEmptyStringMeansFixedThinking() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":true,"
                + "\"thinking_protocol\":\"reasoning_effort\",\"thinking_levels\":[\"low\"],"
                + "\"thinking_disable_value\":\"\"}");

        assertEquals("", def.getThinkingDisableValue());
        assertNull(def.resolveThinkingDisableValue());
        assertFalse(def.isThinkingDisableSupported());
    }

    /** 配置为具体值：原样归一化后作为关闭值发送。 */
    @Test
    void explicitValueIsNormalizedAndUsed() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":true,"
                + "\"thinking_protocol\":\"reasoning_effort\",\"thinking_levels\":[\"low\"],"
                + "\"thinking_disable_value\":\"  NONE  \"}");

        assertEquals("none", def.getThinkingDisableValue());
        assertEquals("none", def.resolveThinkingDisableValue());
    }

    /** 未声明思考能力：不解析出任何关闭值。 */
    @Test
    void modelWithoutThinkingSupportHasNoDisableValue() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":false,"
                + "\"thinking_protocol\":\"reasoning_effort\",\"thinking_levels\":[\"low\"]}");

        assertNull(def.resolveThinkingDisableValue());
        assertFalse(def.isThinkingDisableSupported());
    }

    /**
     * 协议是 NONE：无法表达关闭，即使配置了关闭值也不得发送。
     * 同时 NONE 不等于"不支持思考"——档位由声明决定，配置了档位就仍然可选。
     */
    @Test
    void noneProtocolHasNoDisableSemantics() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":true,"
                + "\"thinking_protocol\":\"none\",\"thinking_levels\":[\"low\",\"high\"]}");

        assertNull(def.resolveThinkingDisableValue());
        assertNull(ReasoningProtocol.NONE.defaultDisableValue());
        assertEquals(List.of("low", "high"), def.getThinkingLevels(),
                "协议 NONE 但显式声明了档位时，档位仍然可用");
    }

    /** 协议 NONE 且未声明档位：既不支持档位，也没有关闭值。 */
    @Test
    void noneProtocolWithoutLevelsExposesNoCapability() throws Exception {
        var def = route("{\"provider\":\"p\",\"model\":\"m\",\"supports_thinking\":true,"
                + "\"thinking_protocol\":\"none\"}");

        assertEquals(List.of(), def.getThinkingLevels());
        assertNull(def.resolveThinkingDisableValue());
    }

    /** 每个可表达关闭的协议都有自己的默认关闭值。 */
    @Test
    void protocolDefaultsCoverEveryExpressibleProtocol() {
        assertEquals("none", ReasoningProtocol.REASONING_EFFORT.defaultDisableValue());
        assertEquals("false", ReasoningProtocol.ENABLE_THINKING.defaultDisableValue());
        assertEquals("disabled", ReasoningProtocol.THINKING_OBJECT.defaultDisableValue());
        assertNull(ReasoningProtocol.NONE.defaultDisableValue());
    }
}
