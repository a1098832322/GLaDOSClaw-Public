package com.zl.ai.gladosclaw.session;

import java.util.ArrayList;
import java.util.List;

/**
 * 一轮对话的结构化摘要。模型只生成一次，界面报告和后续上下文分别读取不同字段。
 */
public record TurnDigest(
        String contextSummary,
        List<String> decisions,
        List<String> facts,
        List<String> constraints,
        List<String> openItems,
        String status,
        List<String> files,
        List<String> pending) {

    public TurnDigest {
        contextSummary = contextSummary == null ? "" : contextSummary.trim();
        decisions = clean(decisions);
        facts = clean(facts);
        constraints = clean(constraints);
        openItems = clean(openItems);
        status = status == null ? "" : status.trim();
        files = clean(files);
        pending = clean(pending);
    }

    public TurnDigest(String contextSummary, List<String> decisions, List<String> facts,
                      List<String> constraints, List<String> openItems) {
        this(contextSummary, decisions, facts, constraints, openItems, "", List.of(), List.of());
    }

    public static TurnDigest empty() {
        return new TurnDigest("", List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of());
    }

    public TurnDigest withExecution(String nextStatus, List<String> nextFiles, List<String> nextPending) {
        return new TurnDigest(contextSummary, decisions, facts, constraints, openItems,
                nextStatus, nextFiles, nextPending);
    }

    private static List<String> clean(List<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (value == null) continue;
            String text = value.trim();
            if (!text.isEmpty() && !result.contains(text)) result.add(text);
        }
        return List.copyOf(result);
    }
}
