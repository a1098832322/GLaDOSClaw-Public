package com.zl.ai.gladosclaw.config.imageschema;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 能力证据等级（需求 §4.1 / §12.1）：能力声明的可信度，决定 UI 是否
 * 显示「未确认」以及配置向导是否允许直接启用。
 *
 * <p>与 Phase 0 协议差异矩阵的证据等级对应：只有经过测试或厂商文档确认的
 * 能力才能标 TESTED；从未经验证的能力不得自动开启。</p>
 */
public enum EvidenceLevel {

    /** 有针对性测试（stub/单测）覆盖该行为。 */
    TESTED("tested"),

    /** 有厂商官方文档依据，但本地未实测。 */
    DOCUMENTED("documented"),

    /** 管理员/用户显式声明（自担正确性责任）。 */
    CONFIGURED("configured"),

    /** 由旧配置字段或协议推导（推导值，非厂商事实）。 */
    DERIVED("derived"),

    /** 未验证：默认关闭，UI 显示「未确认」，不参与自动能力判断。 */
    UNVERIFIED("unverified");

    private final String wireValue;

    EvidenceLevel(String wireValue) { this.wireValue = wireValue; }

    @JsonValue
    public String wireValue() { return wireValue; }

    @JsonCreator
    public static EvidenceLevel fromJson(String value) {
        if (value == null || value.isBlank()) return DERIVED;
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        for (EvidenceLevel level : values()) {
            if (level.wireValue.equals(normalized)) return level;
        }
        throw new IllegalArgumentException("未知证据等级：" + value
                + "（合法值：tested/documented/configured/derived/unverified）");
    }

    /** 是否允许参与自动能力判断（未验证能力 fail closed）。 */
    public boolean isTrusted() {
        return this == TESTED || this == DOCUMENTED || this == CONFIGURED || this == DERIVED;
    }
}
