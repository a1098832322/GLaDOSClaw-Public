package com.zl.ai.gladosclaw.security;

import java.util.List;

/**
 * One structured security audit verdict (§8.3).
 *
 * <p>Only the enum decisions {@code ALLOW}, {@code DENY} and {@code REQUIRE_HUMAN}
 * exist. Natural-language reassurance never constitutes approval, and an
 * {@code ALLOW} is an opinion about the exact bound operation only — it cannot
 * widen a path, replace a command or mint an authorization scope.</p>
 */
public record AiAuditVerdict(
        Decision decision,
        String riskLevel,
        List<String> reasonCodes,
        String summary,
        List<String> matchedRisks,
        List<String> uncertainties,
        String model,
        String errorCode,
        long latencyMs) {

    public enum Decision { ALLOW, DENY, REQUIRE_HUMAN }

    public AiAuditVerdict {
        decision = decision == null ? Decision.REQUIRE_HUMAN : decision;
        riskLevel = riskLevel == null || riskLevel.isBlank() ? "UNKNOWN" : riskLevel;
        reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        summary = summary == null ? "" : summary;
        matchedRisks = matchedRisks == null ? List.of() : List.copyOf(matchedRisks);
        uncertainties = uncertainties == null ? List.of() : List.copyOf(uncertainties);
        model = model == null ? "" : model;
        errorCode = errorCode == null ? "" : errorCode;
        latencyMs = Math.max(0L, latencyMs);
    }

    /** True only for an explicit, well-formed ALLOW on the bound operation. */
    public boolean allows() { return decision == Decision.ALLOW; }

    /** True when a human must decide: DENY, uncertainty, or any failure. */
    public boolean requiresHuman() { return decision != Decision.ALLOW; }

    public static AiAuditVerdict requireHuman(String errorCode, String summary) {
        return new AiAuditVerdict(Decision.REQUIRE_HUMAN, "UNKNOWN", List.of(errorCode),
                summary, List.of(), List.of(), "", errorCode, 0L);
    }

    public static AiAuditVerdict unavailable(String errorCode, String summary) {
        return requireHuman(errorCode, summary);
    }

    /** One-line explanation shown on the approval card. */
    public String describe() {
        StringBuilder builder = new StringBuilder();
        builder.append(switch (decision) {
            case ALLOW -> "审计模型建议放行";
            case DENY -> "审计模型建议拒绝";
            case REQUIRE_HUMAN -> "审计模型无法确定，需人工判断";
        });
        if (!riskLevel.isBlank() && !"UNKNOWN".equals(riskLevel)) {
            builder.append("（风险 ").append(riskLevel).append("）");
        }
        if (!summary.isBlank()) builder.append("：").append(summary);
        return builder.toString();
    }
}
