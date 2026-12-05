package com.zl.ai.gladosclaw.providers;

/**
 * 费用报价三态（需求 §4.1 / §8.4）。
 *
 * <p>只有两种形态，且互斥：</p>
 * <ul>
 *   <li>{@link Kind#CONFIRMED_ESTIMATE}：模型配置了单价，{@link #amount()} 是
 *       「单价 × 张数」的确定预估；</li>
 *   <li>{@link Kind#UNKNOWN}：模型没配单价、或选型尚未确定——此时
 *       {@link #amount()} <b>必须为 null</b>，绝不能拿 0 冒充。</li>
 * </ul>
 *
 * <p>「未知 ≠ 0」是硬约束：0 会被下游当成「免费」从而绕过费用确认，因此这里用
 * 构造期校验把住，而不是靠调用方自觉。</p>
 *
 * @param kind     报价形态
 * @param amount   预估总额（元）；{@code UNKNOWN} 时必须为 null
 * @param currency 币种（当前仅 CNY）
 * @param basis    计价依据（人话，如「qwen-image-3.0 单价 ¥0.15 × 4 张」）
 * @param note     {@code UNKNOWN} 时的原因说明（人话）
 */
public record CostQuote(Kind kind, Double amount, String currency, String basis, String note) {

    public enum Kind {
        /** 有确定预估。 */
        CONFIRMED_ESTIMATE,
        /** 无法给出预估：不得当作 0，必须人工确认。 */
        UNKNOWN
    }

    public static final String CURRENCY_CNY = "CNY";

    public CostQuote {
        if (kind == null) throw new IllegalArgumentException("CostQuote.kind 不能为空");
        if (kind == Kind.UNKNOWN && amount != null) {
            throw new IllegalArgumentException("费用未知时不得携带金额（未知 ≠ 0）");
        }
        if (kind == Kind.CONFIRMED_ESTIMATE && (amount == null || amount < 0)) {
            throw new IllegalArgumentException("确定预估必须携带非负金额");
        }
    }

    /** 确定预估：单价 × 张数。 */
    public static CostQuote estimate(double amount, String basis) {
        return new CostQuote(Kind.CONFIRMED_ESTIMATE, amount, CURRENCY_CNY, basis, null);
    }

    /** 未知报价：只解释原因，不带金额。 */
    public static CostQuote unknown(String note) {
        return new CostQuote(Kind.UNKNOWN, null, CURRENCY_CNY, null, note);
    }

    public boolean isKnown() {
        return kind == Kind.CONFIRMED_ESTIMATE;
    }

    /**
     * 展示文案（任务卡、确认弹窗、审计共用）。
     *
     * <p>{@code UNKNOWN} 一律显示「费用未知」，绝不退化成「¥0」。</p>
     */
    public String display() {
        if (kind == Kind.UNKNOWN) {
            return note == null || note.isBlank() ? "费用未知" : "费用未知（" + note + "）";
        }
        return "预估 ¥" + fmt(amount) + (basis == null || basis.isBlank() ? "" : "（" + basis + "）");
    }

    private static String fmt(double value) {
        return value >= 0.01
                ? String.format(java.util.Locale.ROOT, "%.2f", value)
                : String.format(java.util.Locale.ROOT, "%.4f", value);
    }
}
