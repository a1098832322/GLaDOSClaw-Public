package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内置模型参数表（AI 推荐兜底）的查找语义。
 *
 * <p>重点验证"不猜"：精确/别名/版本后缀能命中；查不到必须返回空，让调用方诚实提示
 * 用户手动填写，而不是拿一个相近模型顶替。</p>
 */
class BuiltinModelProfilesTest {

    @Test
    @DisplayName("精确 ID 与别名都能命中，返回规范模型 ID")
    void exactAndAliasMatch() {
        assertEquals("deepseek-flash", BuiltinModelProfiles.find("deepseek-flash").orElseThrow().id());
        assertEquals("deepseek-flash", BuiltinModelProfiles.find("deepseek-v4-flash").orElseThrow().id());
        assertEquals("gpt-5.2", BuiltinModelProfiles.find("GPT-5.2").orElseThrow().id());
        assertEquals("glm-5", BuiltinModelProfiles.find("zhipu-glm-5").orElseThrow().id());
    }

    @Test
    @DisplayName("带网关前缀与日期后缀的写法能归一化命中")
    void gatewayPrefixAndVersionSuffixMatch() {
        assertEquals("claude-opus-4-5",
                BuiltinModelProfiles.find("anthropic/claude-opus-4-5-20251101").orElseThrow().id());
        assertEquals("kimi-k2.6",
                BuiltinModelProfiles.find("moonshot:kimi-k2.6").orElseThrow().id());
        assertEquals("qwen3-max",
                BuiltinModelProfiles.find("qwen3-max-2025-09-23").orElseThrow().id());
    }

    @Test
    @DisplayName("短名不会误命中长名：claude-opus-4 不匹配 claude-opus-4-5")
    void shortNameDoesNotSwallowLongName() {
        assertTrue(BuiltinModelProfiles.find("claude-opus-4").isEmpty());
    }

    @Test
    @DisplayName("查不到时返回空，不编造；建议列表只给真实存在的内置条目")
    void unknownModelIsHonestlyEmpty() {
        assertTrue(BuiltinModelProfiles.find("totally-made-up-model-9000").isEmpty());
        assertTrue(BuiltinModelProfiles.find("").isEmpty());
        assertTrue(BuiltinModelProfiles.find(null).isEmpty());
        List<String> suggestions = BuiltinModelProfiles.suggest("gpt", 3);
        assertFalse(suggestions.isEmpty());
        assertTrue(suggestions.stream().allMatch(id -> BuiltinModelProfiles.find(id).isPresent()));
    }

    @Test
    @DisplayName("只有 reasoning_effort 协议声明档位，避免配置了发不出去的档位")
    void levelsOnlyForReasoningEffort() {
        for (BuiltinModelProfiles.Profile profile : BuiltinModelProfiles.all()) {
            if (profile.protocol() == ReasoningProtocol.REASONING_EFFORT) continue;
            assertTrue(profile.levels().isEmpty(), profile.id() + " 不应声明档位");
            assertEquals("", profile.defaultLevel(), profile.id() + " 不应声明默认档位");
        }
        assertEquals(List.of("none", "low", "medium", "high", "xhigh"),
                BuiltinModelProfiles.find("gpt-5.2").orElseThrow().levels());
    }

    @Test
    @DisplayName("思考参数模板：id 唯一、协议可表达、档位约束与配置表口径一致")
    void thinkingPresetsAreSelfConsistent() {
        List<BuiltinModelProfiles.ThinkingPreset> presets = BuiltinModelProfiles.thinkingPresets();
        assertFalse(presets.isEmpty());
        assertEquals(presets.size(), presets.stream().map(BuiltinModelProfiles.ThinkingPreset::id).distinct().count(),
                "模板 id 必须唯一，否则前端下拉会串值");
        for (BuiltinModelProfiles.ThinkingPreset preset : presets) {
            assertFalse(preset.label().isBlank(), preset.id() + " 缺少展示名");
            assertTrue(preset.supportsThinking(), preset.id() + " 是思考模板，必须建议打开支持思考");
            assertNotEquals(ReasoningProtocol.NONE, preset.protocol(),
                    preset.id() + " 的协议无法表达思考参数，不应做成模板");
            if (preset.protocol() != ReasoningProtocol.REASONING_EFFORT) {
                assertTrue(preset.levels().isEmpty(), preset.id() + " 非 reasoning_effort 协议不应带档位");
                assertEquals("", preset.defaultLevel(), preset.id() + " 非 reasoning_effort 协议不应带默认档位");
            } else if (!preset.levels().isEmpty() && !preset.defaultLevel().isEmpty()) {
                assertTrue(preset.levels().contains(preset.defaultLevel()),
                        preset.id() + " 的默认档位必须是档位列表中的一项");
            }
        }
    }

    @Test
    @DisplayName("模板列出的适用模型都能在内置表里查到，不写不存在的模型")
    void presetExamplesExistInProfileTable() {
        for (BuiltinModelProfiles.ThinkingPreset preset : BuiltinModelProfiles.thinkingPresets()) {
            for (String example : preset.examples()) {
                assertTrue(BuiltinModelProfiles.find(example).isPresent(),
                        preset.id() + " 引用了内置表里不存在的模型 " + example);
            }
        }
    }

    @Test
    @DisplayName("模板按协议 wire value 序列化，前端拿到的是 reasoning_effort 而不是枚举名")
    void presetsSerializeProtocolAsWireValue() {
        var node = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(
                BuiltinModelProfiles.thinkingPresets());
        assertTrue(node.isArray());
        assertTrue(node.get(0).path("protocol").asText().matches("reasoning_effort|enable_thinking|thinking_object"));
    }

    @Test
    @DisplayName("输出上限按模型 ID / 别名 / 网关前缀都能查到，查不到返回 null 而不是猜")
    void maxOutputTokensLookup() {
        assertEquals(Integer.valueOf(128_000), BuiltinModelProfiles.maxOutputTokens("gpt-5.2"));
        assertEquals(Integer.valueOf(128_000), BuiltinModelProfiles.maxOutputTokens("openai/gpt-5.2"));
        assertEquals(Integer.valueOf(128_000), BuiltinModelProfiles.maxOutputTokens("gpt-5.2-chat-latest"));
        assertEquals(Integer.valueOf(393_216), BuiltinModelProfiles.maxOutputTokens("deepseek-flash"));
        assertEquals(Integer.valueOf(64_000), BuiltinModelProfiles.maxOutputTokens("claude-opus-4-5"));
        // Kimi 的输出上限是「上下文 − 输入」，没有固定数字，刻意不收录
        assertNull(BuiltinModelProfiles.maxOutputTokens("kimi-k2.6"));
        assertNull(BuiltinModelProfiles.maxOutputTokens("totally-made-up-model-9000"));
        assertNull(BuiltinModelProfiles.maxOutputTokens(null));
    }

    @Test
    @DisplayName("输出上限为正数，且未收录的模型确实查不到（不用相近模型顶替）")
    void maxOutputTableIsSane() {
        for (BuiltinModelProfiles.Profile profile : BuiltinModelProfiles.all()) {
            Integer limit = BuiltinModelProfiles.maxOutputTokensForProfile(profile.id());
            if (limit == null) continue;
            assertTrue(limit > 0, profile.id() + " 的输出上限必须为正数");
        }
        assertEquals(Integer.valueOf(128_000), BuiltinModelProfiles.maxOutputTokensForProfile("gpt-5.2"));
        assertNull(BuiltinModelProfiles.maxOutputTokensForProfile("kimi-k2.6"));
        assertNull(BuiltinModelProfiles.maxOutputTokensForProfile("not-a-profile"));
    }

    @Test
    @DisplayName("模板里的输出上限与所属模型一致，不出现模板和配置表打架")
    void presetMaxOutputMatchesProfiles() {
        for (BuiltinModelProfiles.ThinkingPreset preset : BuiltinModelProfiles.thinkingPresets()) {
            if (preset.maxOutputTokens() == null) continue;
            for (String example : preset.examples()) {
                assertEquals(preset.maxOutputTokens(), BuiltinModelProfiles.maxOutputTokens(example),
                        preset.id() + " 的输出上限与 " + example + " 的配置表取值不一致");
            }
        }
    }
}
