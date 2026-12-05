package com.zl.ai.gladosclaw.session;

import java.util.Map;

/** 有界的文件变更快照；不依赖截断且不可逆的 argsSummary 来重建历史。 */
public record FileChangeRecord(String path, String op, String before, String after, boolean truncated) {
    private static final int PREVIEW_LIMIT = 4000;

    public static FileChangeRecord from(String tool, Map<String, Object> args) {
        if (args == null || !("write_file".equals(tool) || "edit_file".equals(tool))) return null;
        String path = text(args.get("path"));
        if (path.isBlank()) return null;
        boolean edit = "edit_file".equals(tool);
        String before = edit ? text(args.get("old_text")) : "";
        String after = text(args.get(edit ? "new_text" : "content"));
        return new FileChangeRecord(ExecutionEventRecord.sanitize(path, 1000), edit ? "edit" : "write",
                ExecutionEventRecord.sanitize(before, PREVIEW_LIMIT), ExecutionEventRecord.sanitize(after, PREVIEW_LIMIT),
                before.length() > PREVIEW_LIMIT || after.length() > PREVIEW_LIMIT);
    }

    public static FileChangeRecord fromHistory(java.util.List<com.zl.ai.gladosclaw.providers.Message> history, ExecutionEventRecord event) {
        if (event.getFileChange() != null) return event.getFileChange();
        return history.stream().filter(message -> message.getToolCalls() != null)
                .flatMap(message -> message.getToolCalls().stream())
                .filter(call -> java.util.Objects.equals(event.getActivityId(), call.getId()))
                .map(call -> from(call.getName(), call.getArguments())).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    private static String text(Object value) { return value == null ? "" : String.valueOf(value); }
}
