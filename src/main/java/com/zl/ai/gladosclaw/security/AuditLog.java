package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Map;

/**
 * 结构化安全审计事件（FR-X-R04）。
 *
 * <p>统一记录配对签发/批准/撤销、渠道拒绝/限流/健康、角色变更、权限拒绝等事件。
 * 事件包含 actor、action、target、result 与时间；绝不包含秘密、pairing code
 * 原文或消息正文。</p>
 */
public final class AuditLog {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.audit");

    private AuditLog() {}

    /** 记录一条审计事件（info 级）。 */
    public static void event(String action, String actor, String target, String result) {
        logger.info("AUDIT", Map.of(
                "action", safe(action),
                "actor", safe(actor),
                "target", safe(target),
                "result", safe(result)));
    }

    /** 记录一条审计事件（自定义日志级别字段 outcome，便于检索拒绝类事件）。 */
    public static void denied(String action, String actor, String target, String reason) {
        logger.warn("AUDIT", Map.of(
                "action", safe(action),
                "actor", safe(actor),
                "target", safe(target),
                "result", "DENY",
                "reason", safe(reason)));
    }

    /** Records a denial with the request correlation ID used by HTTP control APIs. */
    public static void denied(String action, String actor, String target, String reason, String requestId) {
        logger.warn("AUDIT", Map.of(
                "action", safe(action),
                "actor", safe(actor),
                "target", safe(target),
                "result", "DENY",
                "reason", safe(reason),
                "requestId", safe(requestId),
                "timestamp", System.currentTimeMillis()));
    }

    /**
     * 带结构化附加字段的审计事件（FR-BOT-M05）。
     *
     * <p>供媒体发送与 BOT 策略决策记录 kind/mimeType/size/sha256/decision/reason_code
     * 等维度。<b>调用方必须自行保证 extra 不含 base64 内容、Bot Token、API Key、
     * 完整签名 URL 或文件敏感内容摘要</b>——本方法只做长度截断，不做内容识别。</p>
     */
    public static void event(String action, String actor, String target, String result,
                             Map<String, Object> extra) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("action", safe(action));
        fields.put("actor", safe(actor));
        fields.put("target", safe(target));
        fields.put("result", safe(result));
        if (extra != null) {
            extra.forEach((key, value) -> {
                if (key == null || key.isBlank()) return;
                fields.put(key, value instanceof Number || value instanceof Boolean
                        ? value : safe(String.valueOf(value)));
            });
        }
        logger.info("AUDIT", fields);
    }

    /** 带结构化附加字段的拒绝审计事件。 */
    public static void denied(String action, String actor, String target, String reason,
                              Map<String, Object> extra) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("action", safe(action));
        fields.put("actor", safe(actor));
        fields.put("target", safe(target));
        fields.put("result", "DENY");
        fields.put("reason", safe(reason));
        if (extra != null) {
            extra.forEach((key, value) -> {
                if (key == null || key.isBlank()) return;
                fields.put(key, value instanceof Number || value instanceof Boolean
                        ? value : safe(String.valueOf(value)));
            });
        }
        logger.warn("AUDIT", fields);
    }

    private static String safe(String value) {
        if (value == null) return "";
        String normalized = value.replaceAll("[\\r\\n]", " ").trim();
        return normalized.length() > 256 ? normalized.substring(0, 256) : normalized;
    }
}
