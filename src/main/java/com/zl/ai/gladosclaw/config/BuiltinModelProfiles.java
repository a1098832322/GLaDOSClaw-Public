package com.zl.ai.gladosclaw.config;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 内置模型参数配置表（离线兜底）。
 *
 * <p>背景：模型设置页的「AI 推荐」依赖联网搜索 + 对话模型，两个环节任一不可用就会失败
 * （常见是思考模型把输出预算耗在 reasoning 上，返回空 content）。此时不应让用户空手
 * 而归，也不应该靠猜——这里维护一份**已核实来源**的常见模型参数，作为 AI 推荐不可用
 * 时的兜底；配置表里也查不到时，接口必须诚实返回「查不到，请手动输入」，绝不编造。</p>
 *
 * <p>数据口径（2026-11 核实）：</p>
 * <ul>
 *   <li>DeepSeek：<a href="https://api-docs.deepseek.com/guides/thinking_mode">Thinking Mode</a>
 *       ——{@code thinking.type=enabled/disabled} + {@code reasoning_effort=low/high/max}；</li>
 *   <li>Moonshot Kimi K2.x：256K 上下文、{@code thinking.type} 混合思考、固定采样参数；</li>
 *   <li>智谱 GLM：{@code thinking.type} 开关，GLM-5 系列 200K/1M 上下文；</li>
 *   <li>OpenAI GPT-5.x：{@code reasoning_effort} 支持 none/low/medium/high/xhigh；</li>
 *   <li>Anthropic Claude：{@code thinking.type} + {@code budget_tokens}；</li>
 *   <li>阿里 Qwen3：{@code enable_thinking} 布尔开关（DashScope）。</li>
 * </ul>
 *
 * <p><b>为什么不给非 reasoning_effort 协议填档位</b>：本系统的思考协议是单选
 * （{@code thinking_object} 只发 {@code thinking.type}，不再附档位）。若把 DeepSeek 的
 * {@code reasoning_effort=low/high/max} 塞进 {@code thinking_object} 的档位里，前端会
 * 展示一组实际发不出去的档位，属于"看起来能配、发了不生效"的谎报。因此这里只在
 * {@code REASONING_EFFORT} 协议下声明档位，其余协议把原生档位写进 {@code note} 说明。</p>
 *
 * <p>刻意不收录无法核实的字段：{@code maxContextSize} / {@code supportsVision} 为
 * {@code null} 表示"证据不足"，前端显示「无法确定」，不做推测。</p>
 */
public final class BuiltinModelProfiles {

    /**
     * 一条内置模型参数。
     *
     * @param id              规范模型 ID
     * @param aliases         别名（不同网关的写法、旧名）
     * @param supportsThinking 是否支持思考
     * @param protocol        本系统可映射的思考参数协议；{@link ReasoningProtocol#NONE}
     *                        表示当前四协议都无法表达（不等于模型没有思考能力）
     * @param levels          思考档位，仅 {@code REASONING_EFFORT} 协议有意义
     * @param defaultLevel    默认档位；空串表示厂商默认
     * @param disableValue    关闭值；空串表示不可关闭；null 表示使用协议默认
     * @param thinkingCertain 思考参数是否可直接照抄；{@code false} 表示知道模型有思考能力，
     *                        但本系统协议无法完整表达（如 Claude 需要 budget_tokens、
     *                        Gemini 使用 thinking_level），需人工确认
     * @param maxContextSize  上下文窗口（token），null 为证据不足
     * @param supportsVision  是否支持图片输入，null 为证据不足
     * @param note            人工可读说明（含限制与出处提示）
     */
    public record Profile(
            String id,
            List<String> aliases,
            boolean supportsThinking,
            ReasoningProtocol protocol,
            List<String> levels,
            String defaultLevel,
            String disableValue,
            boolean thinkingCertain,
            Integer maxContextSize,
            Boolean supportsVision,
            String note) {

        public Profile {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
            levels = levels == null ? List.of() : List.copyOf(levels);
        }
    }

    private static final List<Profile> PROFILES = List.of(
            // ---------------- DeepSeek ----------------
            new Profile("deepseek-flash",
                    List.of("deepseek-v4-flash", "deepseek-v4.1-flash", "deepseek-v4-flash-vision-exp"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    1_000_000, true,
                    "DeepSeek-V4.1-Flash：1M 上下文 / 384K 最大输出，支持图片输入。"
                            + "思考默认开启，用 thinking.type=enabled/disabled 开关；原生还支持 "
                            + "reasoning_effort=low/high/max，但本系统思考协议为单选，选了 thinking_object "
                            + "就不会再发档位——需要档位时请把协议改成 reasoning_effort。"
                            + "思考模式下 temperature 无效，带工具时 reasoning_content 需回传。"),
            new Profile("deepseek-v4-pro",
                    List.of("deepseek-pro", "deepseek-v4-pro-0813"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    1_000_000, false,
                    "DeepSeek-V4-Pro：1M 上下文 / 384K 最大输出，纯文本。"
                            + "思考默认开启，thinking.type 开关；原生 reasoning_effort=low/high/max 需改用 "
                            + "reasoning_effort 协议才会发送。"),
            new Profile("deepseek-chat",
                    List.of("deepseek-reasoner"),
                    false, ReasoningProtocol.NONE,
                    List.of(), "", "", true,
                    1_000_000, false,
                    "旧模型名，官方计划 2026-07-24 下线；deepseek-chat 等价于 deepseek-flash 的非思考模式，"
                            + "deepseek-reasoner 等价于思考模式，建议改用 deepseek-flash。"),

            // ---------------- Moonshot Kimi ----------------
            new Profile("kimi-k2.6",
                    List.of("kimi-k2-6", "moonshot-v2-kimi-k2.6"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    262_144, true,
                    "Kimi K2.6：256K 上下文，原生多模态，思考/非思考混合（thinking.type）。"
                            + "固定采样：思考 temperature=1.0、非思考 0.6，top_p=0.95，n=1，"
                            + "presence/frequency_penalty 必须为 0，其他值会被拒绝；默认 max_tokens=32768。"),
            new Profile("kimi-k2.5",
                    List.of(),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    262_144, true,
                    "Kimi K2.5：256K 上下文，原生多模态，思考/非思考混合（thinking.type）；"
                            + "采样参数与 K2.6 同样固定为 temperature 1.0/0.6、top_p 0.95。"),
            new Profile("kimi-k2.7-code",
                    List.of("kimi-k2.7"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "", true,
                    262_144, true,
                    "Kimi K2.7 Code：256K 上下文，始终以思考模式运行（不可关闭），固定 temperature=1.0；"
                            + "不支持 tool_choice=required。"),

            // ---------------- 智谱 GLM ----------------
            new Profile("glm-5",
                    List.of("glm5", "zhipu-glm-5"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    204_800, false,
                    "GLM-5：200K 上下文 / 128K 最大输出，纯文本；thinking.type 开关思考模式，"
                            + "支持结构化输出与上下文缓存。"),
            new Profile("glm-5.1", List.of(), true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true, 204_800, false,
                    "GLM-5.1：200K 上下文 / 128K 输出，纯文本，thinking.type 开关思考。"),
            new Profile("glm-5.2", List.of(), true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true, 1_000_000, false,
                    "GLM-5.2：1M 上下文 / 128K 输出，纯文本，thinking.type 开关思考。"),
            new Profile("glm-5.3", List.of(), true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true, 1_000_000, false,
                    "GLM-5.3：1M 上下文 / 128K 输出，纯文本，thinking.type 开关思考。"),
            new Profile("glm-4.6",
                    List.of("glm4.6"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true,
                    202_752, false,
                    "GLM-4.6：约 200K 上下文（百炼标注 202,752）/ 16K 输出，纯文本，thinking.type 开关思考。"),
            new Profile("glm-4.7", List.of(), true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", true, 204_800, false,
                    "GLM-4.7：200K 上下文 / 128K 输出，纯文本，thinking.type 开关思考。"),

            // ---------------- OpenAI GPT ----------------
            new Profile("gpt-5.2",
                    List.of("gpt-5.2-chat-latest"),
                    true, ReasoningProtocol.REASONING_EFFORT,
                    List.of("none", "low", "medium", "high", "xhigh"), "none", "none", true,
                    400_000, true,
                    "GPT-5.2：400K 上下文 / 128K 输出，支持图片输入；"
                            + "reasoning_effort=none（默认）/low/medium/high/xhigh。"
                            + "temperature、top_p 仅在 effort=none 时可用。"),
            new Profile("gpt-5.2-pro",
                    List.of(),
                    true, ReasoningProtocol.REASONING_EFFORT,
                    List.of("medium", "high", "xhigh"), "medium", "", true,
                    400_000, true,
                    "GPT-5.2 Pro：400K 上下文 / 128K 输出，仅支持 medium/high/xhigh 三档，"
                            + "不可关闭思考；仅 Responses API，不支持结构化输出。"),
            new Profile("gpt-5",
                    List.of("gpt-5.1", "gpt-5-turbo"),
                    true, ReasoningProtocol.REASONING_EFFORT,
                    List.of("minimal", "low", "medium", "high"), "medium", "", true,
                    400_000, true,
                    "GPT-5 / GPT-5.1：400K 上下文，支持图片输入；"
                            + "reasoning_effort=minimal/low/medium/high（无 xhigh，minimal 只是最省，不等于关闭）。"),

            // ---------------- Anthropic Claude ----------------
            new Profile("claude-opus-4-5",
                    List.of("claude-opus-4.5", "claude-opus-4-5-20251101"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", false,
                    200_000, true,
                    "Claude Opus 4.5：200K 上下文 / 64K 输出，支持图片输入。原生思考需要 "
                            + "thinking.type + budget_tokens，本系统协议只发 thinking.type，"
                            + "开启前请先确认接入点是否接受缺省 budget_tokens；原生 effort 支持 low/medium/high。"),
            new Profile("claude-sonnet-4-5",
                    List.of("claude-sonnet-4.5", "claude-sonnet-4-5-20250929"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", false,
                    200_000, true,
                    "Claude Sonnet 4.5：200K 上下文（部分层级提供 1M beta）/ 64K 输出，支持图片；"
                            + "思考需要 thinking.type + budget_tokens，本系统只发 thinking.type，需人工确认。"),
            new Profile("claude-haiku-4-5",
                    List.of("claude-haiku-4.5"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", false,
                    200_000, true,
                    "Claude Haiku 4.5：200K 上下文，支持图片输入；思考需要 thinking.type + budget_tokens，需人工确认。"),
            new Profile("claude-opus-4-6",
                    List.of("claude-opus-4.6"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled", false,
                    1_000_000, true,
                    "Claude Opus 4.6：1M 上下文 / 128K 输出，支持图片；新增自适应思考，"
                            + "同时保留已弃用的 budget_tokens 路径，需人工确认接入点行为。"),
            new Profile("claude-opus-5",
                    List.of("claude-opus-5.5", "claude-opus-5"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "", false,
                    1_000_000, true,
                    "Claude Opus 5 系列：1M 上下文 / 128K 输出，支持图片；"
                            + "始终启用自适应思考（不可关闭），原生 effort 仍可调，需按接入点确认参数名。"),
            new Profile("claude-sonnet-5",
                    List.of("claude-sonnet-5.0"),
                    true, ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "", false,
                    1_000_000, true,
                    "Claude Sonnet 5：1M 上下文 / 128K 输出，支持图片；自适应思考，"
                            + "原生 effort 可调，需按接入点确认参数名。"),

            // ---------------- 阿里通义 Qwen ----------------
            new Profile("qwen3-max",
                    List.of("qwen-max", "qwen3-max-2025-09-23"),
                    true, ReasoningProtocol.ENABLE_THINKING,
                    List.of(), "", "false", true,
                    256_000, null,
                    "Qwen3-Max：256K 上下文 / 128K 输出；思考由 enable_thinking 布尔开关控制（DashScope）。"
                            + "识图能力证据不足，请按所选接入点确认。"),
            new Profile("qwen3.8-max",
                    List.of("qwen3-8-max"),
                    true, ReasoningProtocol.ENABLE_THINKING,
                    List.of(), "", "false", true,
                    256_000, true,
                    "Qwen3.8-Max：256K 上下文，多模态；思考由 enable_thinking 布尔开关控制（DashScope）。"),

            // ---------------- Google Gemini（协议不支持，仅给上下文/识图） ----------------
            new Profile("gemini-3-pro",
                    List.of("gemini-3-pro-preview"),
                    true, ReasoningProtocol.NONE,
                    List.of(), "", "", false,
                    1_048_576, true,
                    "Gemini 3 Pro：1,048,576 上下文 / 65,536 输出，原生多模态。"
                            + "Gemini 3 使用 generationConfig.thinking_level（low/high），"
                            + "本系统当前四种思考协议都不支持该格式，思考参数必须手动确认。")
    );

    /**
     * 各模型的输出上限（token，单次请求）。
     *
     * <p>只收录能查到明确数字的模型：DeepSeek 393,216（阿里云百炼标注）、GLM 131,072
     * （智谱参数表）、OpenAI 128,000（官方规格）、Claude 4.5 家族 64,000、Claude 4.6/5 家族
     * 128,000、Qwen3-Max 32,768（思考模式上限；非思考 65,536）、Gemini 3 Pro 65,536。
     * Kimi 的输出上限是「上下文 − 输入」，没有固定数字，这里不填，避免猜一个值导致长输入时
     * 请求被网关拒绝。</p>
     *
     * <p>用独立映射而不是 {@link Profile} 组件，是为了让"证据不足"保持为缺席（没有条目），
     * 不用在 24 条构造里塞 {@code null} 占位。</p>
     */
    private static final Map<String, Integer> MAX_OUTPUT_TOKENS = Map.ofEntries(
            Map.entry("deepseek-flash", 393_216),
            Map.entry("deepseek-v4-pro", 393_216),
            Map.entry("glm-5", 131_072),
            Map.entry("glm-5.1", 131_072),
            Map.entry("glm-5.2", 131_072),
            Map.entry("glm-5.3", 131_072),
            Map.entry("glm-4.6", 131_072),
            Map.entry("glm-4.7", 131_072),
            Map.entry("gpt-5.2", 128_000),
            Map.entry("gpt-5.2-pro", 128_000),
            Map.entry("gpt-5", 128_000),
            Map.entry("claude-opus-4-5", 64_000),
            Map.entry("claude-sonnet-4-5", 64_000),
            Map.entry("claude-haiku-4-5", 64_000),
            Map.entry("claude-opus-4-6", 128_000),
            Map.entry("claude-opus-5", 128_000),
            Map.entry("claude-sonnet-5", 128_000),
            Map.entry("qwen3-max", 32_768),
            Map.entry("gemini-3-pro", 65_536)
    );

    /**
     * 思考参数模板：把「协议 + 档位 + 默认档位 + 关闭值」打包成一组可直接套用的值。
     *
     * <p>模型设置页的思考参数有四个相互约束的字段，从零手填容易填出"配了但发不出去"
     * 的组合（例如给 {@code thinking_object} 协议填档位）。这里按已核实的厂商行为预置
     * 几组，前端选中后整组写入，用户仍可手改。</p>
     *
     * @param id              模板标识（前端下拉值）
     * @param label           展示名（含厂商与协议，便于对照文档）
     * @param protocol        思考请求协议
     * @param levels          档位；只有 {@code REASONING_EFFORT} 有意义
     * @param defaultLevel    默认档位；空串表示"用厂商默认"
     * @param disableValue    关闭值；空串表示该协议下不可关闭
     * @param supportsThinking 是否建议打开「支持思考」
     * @param certain         参数是否可直接照抄；{@code false} 表示需按接入点人工确认
     * @param maxOutputTokens 该模板适用模型共同的输出上限；null 表示不同模型不一致或证据不足
     * @param note            约束说明（会显示在表单里）
     * @param examples        适用模型示例（都能在 {@link #PROFILES} 里查到）
     */
    public record ThinkingPreset(
            String id,
            String label,
            ReasoningProtocol protocol,
            List<String> levels,
            String defaultLevel,
            String disableValue,
            boolean supportsThinking,
            boolean certain,
            Integer maxOutputTokens,
            String note,
            List<String> examples) {

        public ThinkingPreset {
            levels = levels == null ? List.of() : List.copyOf(levels);
            examples = examples == null ? List.of() : List.copyOf(examples);
            defaultLevel = defaultLevel == null ? "" : defaultLevel;
            disableValue = disableValue == null ? "" : disableValue;
        }
    }

    /**
     * 预置模板列表。取值与 {@link #PROFILES} 的核实结论一致；DeepSeek 的
     * {@code reasoning_effort} 模板对应 profile 说明里"需要档位时改用 reasoning_effort
     * 协议"的那条路径，因此与 profile 的默认协议不同，属于有意为之。
     */
    private static final List<ThinkingPreset> THINKING_PRESETS = List.of(
            new ThinkingPreset("deepseek-effort", "DeepSeek V4 · reasoning_effort（low / high / max）",
                    ReasoningProtocol.REASONING_EFFORT,
                    List.of("low", "high", "max"), "", "",
                    true, true, 393_216,
                    "DeepSeek 原生档位 low/high/max，默认档位留空表示用厂商默认。"
                            + "该协议只发送 reasoning_effort，不发送 thinking.type；"
                            + "要显式关闭思考请改用「thinking.type 开关」模板。",
                    List.of("deepseek-flash", "deepseek-v4-pro")),
            new ThinkingPreset("openai-gpt-5-2", "OpenAI GPT-5.2 · reasoning_effort（含 xhigh）",
                    ReasoningProtocol.REASONING_EFFORT,
                    List.of("none", "low", "medium", "high", "xhigh"), "none", "none",
                    true, true, 128_000,
                    "GPT-5.2 档位 none/low/medium/high/xhigh，默认 none。"
                            + "temperature、top_p 仅在 effort=none 时可用。",
                    List.of("gpt-5.2")),
            new ThinkingPreset("openai-gpt-5", "OpenAI GPT-5 / 5.1 · reasoning_effort",
                    ReasoningProtocol.REASONING_EFFORT,
                    List.of("minimal", "low", "medium", "high"), "medium", "",
                    true, true, 128_000,
                    "GPT-5 / 5.1 档位 minimal/low/medium/high，默认 medium；"
                            + "minimal 只是最省，不等于关闭，关闭值留空。",
                    List.of("gpt-5")),
            new ThinkingPreset("openai-gpt-5-2-pro", "OpenAI GPT-5.2 Pro · 不可关闭",
                    ReasoningProtocol.REASONING_EFFORT,
                    List.of("medium", "high", "xhigh"), "medium", "",
                    true, true, 128_000,
                    "GPT-5.2 Pro 仅支持 medium/high/xhigh，不可关闭思考；仅 Responses API。",
                    List.of("gpt-5.2-pro")),
            new ThinkingPreset("thinking-toggle", "DeepSeek / Kimi / GLM · thinking.type 开关",
                    ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled",
                    true, true, null,
                    "DeepSeek、Kimi、GLM 都用 thinking.type=enabled/disabled 开关思考；"
                            + "该协议不发送档位，所以档位留空；各厂商输出上限不同，不填输出上限。",
                    List.of("deepseek-flash", "kimi-k2.6", "glm-5")),
            new ThinkingPreset("claude-thinking", "Anthropic Claude · thinking.type（需确认）",
                    ReasoningProtocol.THINKING_OBJECT,
                    List.of(), "", "disabled",
                    true, false, null,
                    "Claude 原生需要 thinking.type + budget_tokens；本系统只发送 thinking.type，"
                            + "开启前请确认接入点是否接受缺省 budget_tokens，否则可能报参数缺失。",
                    List.of("claude-opus-4-5", "claude-sonnet-4-5")),
            new ThinkingPreset("qwen-enable-thinking", "阿里 Qwen3 · enable_thinking",
                    ReasoningProtocol.ENABLE_THINKING,
                    List.of(), "", "false",
                    true, true, null,
                    "Qwen3（DashScope）用 enable_thinking 布尔开关控制思考，关闭值为 false；"
                            + "该协议不发送档位。",
                    List.of("qwen3-max", "qwen3.8-max"))
    );

    private BuiltinModelProfiles() {
    }

    public static List<Profile> all() {
        return PROFILES;
    }

    /** 思考参数模板（静态数据，不联网、不依赖模型调用）。 */
    public static List<ThinkingPreset> thinkingPresets() {
        return THINKING_PRESETS;
    }

    /** 规范模型 ID 对应的输出上限；没有可核实数字时返回 {@code null}，由调用方保持留空。 */
    public static Integer maxOutputTokensForProfile(String profileId) {
        return profileId == null ? null : MAX_OUTPUT_TOKENS.get(profileId);
    }

    /** 按用户填写的模型 ID（含别名、网关前缀）查输出上限；查不到返回 {@code null}。 */
    public static Integer maxOutputTokens(String modelId) {
        return find(modelId).map(profile -> MAX_OUTPUT_TOKENS.get(profile.id())).orElse(null);
    }

    /**
     * 按模型 ID 查内置参数：精确 → 别名 → 版本/日期后缀前缀匹配。
     *
     * <p>前缀匹配只接受 {@code -}、{@code _}、{@code .}、{@code :} 或数字紧跟的形式，
     * 避免 {@code claude-opus-4} 误命中 {@code claude-opus-4-5} 这类"短名套长名"。</p>
     */
    public static Optional<Profile> find(String modelId) {
        String normalized = normalize(modelId);
        if (normalized.isEmpty()) return Optional.empty();
        for (Profile profile : PROFILES) {
            if (normalized.equals(normalize(profile.id()))) return Optional.of(profile);
        }
        for (Profile profile : PROFILES) {
            for (String alias : profile.aliases()) {
                if (normalized.equals(normalize(alias))) return Optional.of(profile);
            }
        }
        return PROFILES.stream()
                .filter(profile -> matchesVersioned(normalized, normalize(profile.id())))
                .max((a, b) -> Integer.compare(a.id().length(), b.id().length()));
    }

    /**
     * 相近 ID 建议：仅在查不到时给用户可选项，避免让用户从零手输。
     *
     * @return 最多 {@code limit} 个规范模型 ID
     */
    public static List<String> suggest(String modelId, int limit) {
        String normalized = normalize(modelId);
        if (normalized.isEmpty() || limit <= 0) return List.of();
        Set<String> result = new LinkedHashSet<>();
        for (Profile profile : PROFILES) {
            if (profile.id().contains(normalized) || normalized.contains(profile.id())) {
                result.add(profile.id());
            } else {
                for (String alias : profile.aliases()) {
                    if (alias.contains(normalized) || normalized.contains(alias)) {
                        result.add(profile.id());
                        break;
                    }
                }
            }
            if (result.size() >= limit) break;
        }
        return new ArrayList<>(result);
    }

    /**
     * 去掉厂商前缀与大小写差异。
     *
     * <p>两种网关写法都要兼容：{@code vendor/model}（OpenRouter 系）和
     * {@code provider:model}（部分中转）。前者冒号是版本标签（{@code gpt-5:free}），
     * 后者冒号是厂商前缀（{@code moonshot:kimi-k2.6}），因此按是否出现斜杠分别处理，
     * 避免把 {@code moonshot:kimi-k2.6} 截成 {@code moonshot}。</p>
     */
    static String normalize(String modelId) {
        if (modelId == null) return "";
        String value = modelId.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return "";
        int slash = value.lastIndexOf('/');
        if (slash >= 0 && slash < value.length() - 1) {
            value = value.substring(slash + 1);
            int tag = value.indexOf(':');
            if (tag > 0) value = value.substring(0, tag);
        } else {
            int prefix = value.lastIndexOf(':');
            if (prefix >= 0 && prefix < value.length() - 1) value = value.substring(prefix + 1);
        }
        return value.trim();
    }

    private static boolean matchesVersioned(String candidate, String profileId) {
        if (profileId.isEmpty() || !candidate.startsWith(profileId)) return false;
        String rest = candidate.substring(profileId.length());
        if (rest.isEmpty()) return true;
        char first = rest.charAt(0);
        return first == '-' || first == '_' || first == '.' || Character.isDigit(first);
    }
}
