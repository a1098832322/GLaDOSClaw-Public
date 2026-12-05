package com.zl.ai.gladosclaw.config;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

/**
 * 梦境（Dreaming）记忆整理配置（FR-DR-R09）。
 *
 * <p>配置键对齐 OpenClaw 的 {@code dreaming.*}：默认每天凌晨 3 点执行一次全量
 * sweep；整合安全参数与 {@code MemoryEvolver} 的硬编码默认值保持一致。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DreamingConfig {

    /** OpenClaw 默认调度：每天 03:00。 */
    public static final String DEFAULT_FREQUENCY = "0 3 * * *";
    public static final int DEFAULT_MAX_PROMOTED_SNIPPET_TOKENS = 160;
    public static final double DEFAULT_MAX_PRIOR_ENTRY_LOSS_FRACTION = 0.25;

    /** 是否启用梦境 sweep（默认 true；禁用后 CronService 不再托管 sweep 任务）。 */
    @Getter
    @Setter
    private boolean enabled = true;

    /** 全量 sweep 的 cron 表达式（5 段 UNIX 格式）。 */
    @Getter
    private String frequency = DEFAULT_FREQUENCY;

    /** 日记/整合使用的模型覆盖；留空表示使用全局默认模型。 */
    @Getter
    private String model = "";

    /**
     * 工作空间时区（DR-09）：用于服务端展示时的本地时间（如 CLI 状态）。
     * 留空表示使用浏览器/系统时区并在界面标明；不允许猜测。
     */
    @Getter
    private String timezone = "";

    @Getter
    private DeepPhases phases = new DeepPhases();

    /** 对话日记参数（需求 §5 / §9.2 高级设置）。 */
    @Getter
    private Diary diary = new Diary();

    public void setDiary(Diary diary) { this.diary = diary == null ? new Diary() : diary; }

    /** Lane 2 子代理召回（FR-DR-R04）：默认关闭。 */
    @Getter
    private Lane2 lane2 = new Lane2();

    public void setLane2(Lane2 lane2) { this.lane2 = lane2 == null ? new Lane2() : lane2; }

    /** 记忆自动化策略（需求 §5.2 / §5.3）：默认影子模式，本阶段不存在写入档位。 */
    @Getter
    private Automation automation = new Automation();

    public void setAutomation(Automation automation) {
        this.automation = automation == null ? new Automation() : automation;
    }

    public void setFrequency(String frequency) {
        this.frequency = frequency == null || frequency.isBlank() ? DEFAULT_FREQUENCY : frequency.trim();
    }

    public void setModel(String model) { this.model = model == null ? "" : model.trim(); }

    public void setTimezone(String timezone) { this.timezone = timezone == null ? "" : timezone.trim(); }

    public void setPhases(DeepPhases phases) { this.phases = phases == null ? new DeepPhases() : phases; }

    /** Deep 相位参数（其他相位为 P2 预留，暂不暴露）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DeepPhases {
        @Getter
        private Deep deep = new Deep();

        public void setDeep(Deep deep) { this.deep = deep == null ? new Deep() : deep; }
    }

    /**
     * Lane 2 子代理召回配置（FR-DR-R04）。
     * 仅当确定性意图检测认为用户在问过去/时间线/历史决策，且 Lane 1 无强命中时触发；
     * 默认关闭；失败/超时不阻塞正常回复。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Lane2 {
        /** 默认关闭。 */
        @Getter
        @Setter
        private boolean enabled = false;
        /** 子代理调用超时（毫秒）。 */
        @Setter
        private long timeoutMs = 8000;
        /** 返回的历史条目上限。 */
        @Setter
        private int maxResults = 6;
        /** 子代理模型覆盖；留空使用 dreaming.model 或全局默认。 */
        @Getter
        private String model = "";

        public long getTimeoutMs() { return Math.max(1000, timeoutMs); }

        public int getMaxResults() { return Math.max(1, Math.min(20, maxResults)); }

        public void setModel(String model) { this.model = model == null ? "" : model.trim(); }
    }

    /**
     * 记忆自动化策略（需求 §5.2 自动化等级 / §5.3 阈值确定方式 / §11 后续门禁）。
     *
     * <p><b>本阶段只有影子评估，不存在自动写入长期记忆的档位。</b>模式词表刻意只有
     * {@link #MODE_OFF} 与 {@link #MODE_SHADOW} 两个值：需求 §11 明确「自动晋升不得在
     * 影子评估与安全审查前启用」，因此这里不提供任何写入模式常量，让"不能静默扩大自动
     * 写入范围"（§8.2.4）由类型系统保证，而不是靠调用方自觉。手改配置填别的模式会被
     * {@link #validate()} 拒绝并阻止启动，而不是开启写入。</p>
     *
     * <p>阈值只允许由服务端 {@code config.json} 或环境变量提供，Web API 一律不接受
     * 客户端直接传阈值或 {@code promoted}（§5.3 / §6.5）。</p>
     */
    @Getter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Automation {

        /** 模式：关闭影子评估。 */
        public static final String MODE_OFF = "off";
        /** 模式：只评估并记录"若按新规则会怎样"，不写入任何记忆。 */
        public static final String MODE_SHADOW = "shadow";

        /** 预设档位：保守（默认）。 */
        public static final String TIER_CONSERVATIVE = "conservative";
        /** 预设档位：均衡。 */
        public static final String TIER_BALANCED = "balanced";
        /** 预设档位：积极。 */
        public static final String TIER_EAGER = "eager";

        /** 各阈值的允许区间，供 {@link #validate()} 与界面档位说明共用。 */
        public static final double MIN_SCORE_LOWER = 0.35;
        public static final int MIN_RECALL_LOWER = 1;
        public static final int MIN_QUERIES_LOWER = 1;
        public static final int MIN_STABILITY_DAYS_UPPER = 90;
        public static final int MAX_PROMOTIONS_PER_RUN_UPPER = 100;
        public static final int MAX_PROMOTIONS_PER_DAY_UPPER = 500;
        public static final int MAX_CONTENT_CHARS_LOWER = 50;
        public static final int MAX_CONTENT_CHARS_UPPER = 4000;

        /** 模式：off / shadow。默认影子——只评估，不写入。 */
        @Setter
        private String mode = MODE_SHADOW;

        /** 预设档位；阈值由档位推导，界面只允许选档位。 */
        @Setter
        private String tier = TIER_CONSERVATIVE;

        /** 自动晋升候选的最低综合评分。 */
        @Setter
        private double minScore = 0.75;

        /** 最低召回次数。 */
        @Setter
        private int minRecallCount = 3;

        /** 最低不同查询数（场景多样性）。 */
        @Setter
        private int minUniqueQueries = 2;

        /** 最低稳定性证据跨度（天）：首次记录到最近一次召回之间。 */
        @Setter
        private int minStabilityDays = 3;

        /** 单次整理最多"会晋升"的条数。 */
        @Setter
        private int maxPromotionsPerRun = 5;

        /** 24 小时内最多"会晋升"的条数。 */
        @Setter
        private int maxPromotionsPerDay = 20;

        /** 单条内容长度上限（字符）。 */
        @Setter
        private int maxContentChars = 500;

        public String getMode() {
            return normalizeMode(mode);
        }

        public String getTier() {
            return normalizeTier(tier);
        }

        /** 影子评估是否启用。 */
        public boolean shadowEnabled() {
            return MODE_SHADOW.equals(getMode());
        }

        /** 归一化模式：无法识别时按影子处理，绝不退化成写入。 */
        public static String normalizeMode(String value) {
            if (value == null) return MODE_SHADOW;
            String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
            return MODE_OFF.equals(normalized) ? MODE_OFF : MODE_SHADOW;
        }

        /** 归一化档位：无法识别时按保守处理。 */
        public static String normalizeTier(String value) {
            if (value == null) return TIER_CONSERVATIVE;
            String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
            return switch (normalized) {
                case TIER_BALANCED -> TIER_BALANCED;
                case TIER_EAGER -> TIER_EAGER;
                default -> TIER_CONSERVATIVE;
            };
        }

        /**
         * 策略版本：影响评估结果的字段做稳定哈希。
         *
         * <p>刻意不并入 {@link DreamingConfig#fingerprint()}——后者是日记/反思生成物上的
         * {@code configVersion}，掺入自动化阈值会无谓地改动既有生成物的版本号。</p>
         */
        public String fingerprint() {
            String canonical = String.join("|",
                    getMode(), getTier(),
                    String.valueOf(minScore), String.valueOf(minRecallCount),
                    String.valueOf(minUniqueQueries), String.valueOf(minStabilityDays),
                    String.valueOf(maxPromotionsPerRun), String.valueOf(maxPromotionsPerDay),
                    String.valueOf(maxContentChars));
            try {
                java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return java.util.HexFormat.of().formatHex(hash).substring(0, 12);
            } catch (java.security.NoSuchAlgorithmException e) {
                return Integer.toHexString(canonical.hashCode());
            }
        }

        /**
         * 校验：返回错误说明；合法时返回 null。非法值必须在启动/保存时被拒绝
         * （fail-fast），不允许运行时静默放宽。
         */
        public String validate() {
            String rawMode = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.ROOT);
            if (!MODE_OFF.equals(rawMode) && !MODE_SHADOW.equals(rawMode)) {
                // 关键门禁：任何试图开启自动写入的配置都在这里被挡住
                return "dreaming.automation.mode 只支持 off/shadow；自动晋升写入尚未开放（需求 §11）";
            }
            String rawTier = tier == null ? "" : tier.trim().toLowerCase(java.util.Locale.ROOT);
            if (!TIER_CONSERVATIVE.equals(rawTier) && !TIER_BALANCED.equals(rawTier)
                    && !TIER_EAGER.equals(rawTier)) {
                return "dreaming.automation.tier 只支持 conservative/balanced/eager: " + tier;
            }
            if (minScore < MIN_SCORE_LOWER || minScore > 1.0) {
                return "dreaming.automation.minScore 必须在 [" + MIN_SCORE_LOWER + ", 1.0] 区间";
            }
            if (minRecallCount < MIN_RECALL_LOWER || minRecallCount > 50) {
                return "dreaming.automation.minRecallCount 必须在 [1, 50] 区间";
            }
            if (minUniqueQueries < MIN_QUERIES_LOWER || minUniqueQueries > 20) {
                return "dreaming.automation.minUniqueQueries 必须在 [1, 20] 区间";
            }
            if (minStabilityDays < 0 || minStabilityDays > MIN_STABILITY_DAYS_UPPER) {
                return "dreaming.automation.minStabilityDays 必须在 [0, "
                        + MIN_STABILITY_DAYS_UPPER + "] 区间";
            }
            if (maxPromotionsPerRun < 1 || maxPromotionsPerRun > MAX_PROMOTIONS_PER_RUN_UPPER) {
                return "dreaming.automation.maxPromotionsPerRun 必须在 [1, "
                        + MAX_PROMOTIONS_PER_RUN_UPPER + "] 区间";
            }
            if (maxPromotionsPerDay < 1 || maxPromotionsPerDay > MAX_PROMOTIONS_PER_DAY_UPPER) {
                return "dreaming.automation.maxPromotionsPerDay 必须在 [1, "
                        + MAX_PROMOTIONS_PER_DAY_UPPER + "] 区间";
            }
            if (maxContentChars < MAX_CONTENT_CHARS_LOWER || maxContentChars > MAX_CONTENT_CHARS_UPPER) {
                return "dreaming.automation.maxContentChars 必须在 [" + MAX_CONTENT_CHARS_LOWER
                        + ", " + MAX_CONTENT_CHARS_UPPER + "] 区间";
            }
            return null;
        }

        /** 按预设档位推导弹出的阈值组合，供界面展示当前档位的影响范围。 */
        public java.util.Map<String, Object> thresholds() {
            java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
            values.put("minScore", minScore);
            values.put("minRecallCount", minRecallCount);
            values.put("minUniqueQueries", minUniqueQueries);
            values.put("minStabilityDays", minStabilityDays);
            values.put("maxPromotionsPerRun", maxPromotionsPerRun);
            values.put("maxPromotionsPerDay", maxPromotionsPerDay);
            values.put("maxContentChars", maxContentChars);
            return values;
        }

        /**
         * 应用预设档位：只改阈值，不改模式。
         *
         * <p>界面只发送档位名，阈值由服务端推导（§5.3「界面只允许预设档位或安全范围」），
         * 因此不存在客户端绕过硬门槛的入口。</p>
         */
        public void applyTier(String requested) {
            String normalized = normalizeTier(requested);
            this.tier = normalized;
            switch (normalized) {
                case TIER_BALANCED -> {
                    minScore = 0.65;
                    minRecallCount = 2;
                    minUniqueQueries = 2;
                    minStabilityDays = 2;
                    maxPromotionsPerRun = 10;
                    maxPromotionsPerDay = 50;
                    maxContentChars = 800;
                }
                case TIER_EAGER -> {
                    minScore = 0.5;
                    minRecallCount = 1;
                    minUniqueQueries = 1;
                    minStabilityDays = 1;
                    maxPromotionsPerRun = 20;
                    maxPromotionsPerDay = 100;
                    maxContentChars = 1200;
                }
                default -> {
                    minScore = 0.75;
                    minRecallCount = 3;
                    minUniqueQueries = 2;
                    minStabilityDays = 3;
                    maxPromotionsPerRun = 5;
                    maxPromotionsPerDay = 20;
                    maxContentChars = 500;
                }
            }
        }
    }


    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Deep {
        /** 单条晋升片段的最大 token 数。 */
        private int maxPromotedSnippetTokens = DEFAULT_MAX_PROMOTED_SNIPPET_TOKENS;

        /** 整合允许的最大旧条目丢失比例（超过则拒绝重写、回退纯追加）。 */
        private double maxPriorEntryLossFraction = DEFAULT_MAX_PRIOR_ENTRY_LOSS_FRACTION;

    }

    /**
     * 对话日记配置（需求 §5 / §9.2）。
     *
     * <p>默认值面向普通用户：单次整理的输入规模有界，避免一次梦境把当天所有长会话
     * 原样塞进提示词；自动生成默认开启，按工作空间时区在次日梦境周期生成前一自然日。</p>
     */
    @Getter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Diary {
        /** 单会话送入模型的正文上限（字符）。 */
        @Setter
        private int maxCharsPerSession = 6000;

        /** 单篇日记覆盖的会话数上限。 */
        @Setter
        private int maxSessionsPerDiary = 20;

        /** 日记保留天数（0 表示不清理）。 */
        @Setter
        private int retentionDays = 90;

        /** 是否在梦境周期自动生成前一自然日的日记。 */
        @Setter
        private boolean autoGenerate = true;

        /**
         * 是否允许浅睡自动从主对话提取短期记忆候选（需求 §6.2 / §9.2）。
         *
         * <p>关闭后浅睡只做确定性去重，不产生新的短期候选；已有的候选不受影响。</p>
         */
        @Setter
        private boolean extractShortTermCandidates = true;

        public int getMaxCharsPerSession() {
            return Math.max(500, maxCharsPerSession);
        }

        public int getMaxSessionsPerDiary() {
            return Math.max(1, Math.min(200, maxSessionsPerDiary));
        }

        public int getRetentionDays() {
            return Math.max(0, retentionDays);
        }
    }

    /**
     * 生成物携带的配置版本（需求 §16 阶段六：增加来源和配置版本）。
     *
     * <p>对影响整理结果的字段做一次稳定哈希：调度、时区、模型、日记上限与深睡阈值。
     * 配置变更后，旧的日记/反思记录仍能看出"当时是用哪一版配置生成的"，
     * 便于排查"改了配置之后结果为什么变了"。</p>
     */
    public String fingerprint() {
        Deep deep = phases.getDeep();
        Diary diaryConfig = diary;
        String canonical = String.join("|",
                String.valueOf(enabled),
                String.valueOf(frequency),
                String.valueOf(timezone),
                String.valueOf(model),
                String.valueOf(diaryConfig.getMaxCharsPerSession()),
                String.valueOf(diaryConfig.getMaxSessionsPerDiary()),
                String.valueOf(diaryConfig.getRetentionDays()),
                String.valueOf(diaryConfig.isAutoGenerate()),
                String.valueOf(diaryConfig.isExtractShortTermCandidates()),
                String.valueOf(deep.getMaxPromotedSnippetTokens()),
                String.valueOf(deep.getMaxPriorEntryLossFraction()));
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(canonical.hashCode());
        }
    }

    /**
     * 配置校验：返回错误说明；合法时返回 null。
     * 非法组合必须在启动/保存时被拒绝（fail-fast），不允许运行时静默放宽。
     */
    public String validate() {
        if (frequency == null || frequency.isBlank()) {
            return "dreaming.frequency 不能为空";
        }
        try {
            new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX)).parse(frequency);
        } catch (IllegalArgumentException e) {
            return "dreaming.frequency 不是合法的 5 段 UNIX cron 表达式: " + frequency;
        }
        if (timezone != null && !timezone.isBlank()) {
            try {
                java.time.ZoneId.of(timezone);
            } catch (Exception e) {
                return "dreaming.timezone 不是合法的时区标识: " + timezone;
            }
        }
        Deep deep = phases.getDeep();
        if (deep.getMaxPromotedSnippetTokens() <= 0) {
            return "dreaming.phases.deep.maxPromotedSnippetTokens 必须为正整数";
        }
        if (deep.getMaxPriorEntryLossFraction() <= 0 || deep.getMaxPriorEntryLossFraction() > 1) {
            return "dreaming.phases.deep.maxPriorEntryLossFraction 必须在 (0, 1] 区间";
        }
        // 记忆自动化：模式/档位/阈值全部 fail-fast（含"禁止自动写入档位"的门禁）
        return automation == null ? null : automation.validate();
    }
}
