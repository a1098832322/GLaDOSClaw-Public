package com.zl.ai.gladosclaw.capability.checklist;

import com.zl.ai.gladosclaw.capability.CapabilityPackScope;

/** Produces a fresh delivery reminder for each turn; no verification state leaks between turns. */
public final class PackChecklistTracker {
    private final PackChecklistEvaluator evaluator;

    public PackChecklistTracker() {
        this(new PackChecklistEvaluator());
    }

    public PackChecklistTracker(PackChecklistEvaluator evaluator) {
        if (evaluator == null) throw new IllegalArgumentException("evaluator must not be null");
        this.evaluator = evaluator;
    }

    public PackChecklistEvaluator.Result track(CapabilityPackScope.Snapshot snapshot,
                                                PackChecklistEvaluator.Input input) {
        return evaluator.evaluate(snapshot, input);
    }

    public boolean shouldRemind(PackChecklistEvaluator.Result result) {
        return result != null && result.packs().values().stream().anyMatch(pack -> !pack.accepted());
    }

    /**
     * Lists every unresolved item. UNKNOWN deliberately never auto-passes: pure writing,
     * review and overall workflow quality need a delivery note or independent review.
     */
    public String reminder(PackChecklistEvaluator.Result result) {
        if (!shouldRemind(result)) return "";
        StringBuilder text = new StringBuilder("能力包交付验收提醒（工具证据不等于整体质量验收）：\n");
        result.packs().values().forEach(pack -> {
            if (pack.accepted()) return;
            text.append("- ").append(pack.packId()).append('\n');
            pack.items().forEach(item -> {
                if (item.type() == PackChecklistEvaluator.EvidenceType.VERIFIED) return;
                text.append("  - [").append(item.type() == PackChecklistEvaluator.EvidenceType.UNVERIFIED
                                ? "证据不足" : "无法自动核验").append("] ")
                        .append(item.item()).append("；证据：")
                        .append(String.join(" | ", item.evidence())).append('\n');
            });
        });
        text.append("请在交付说明中如实列出完成情况、证据和未满足项；不要将 UNKNOWN/UNVERIFIED 伪称已验证。");
        return text.toString();
    }

    public String trackAndRemind(CapabilityPackScope.Snapshot snapshot, PackChecklistEvaluator.Input input) {
        return reminder(track(snapshot, input));
    }
}
