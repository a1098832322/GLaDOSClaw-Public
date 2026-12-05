package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.capability.CapabilityPackRecommender;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.capability.CapabilityPackScope;

import java.util.List;
import java.util.Map;

/** Phase 2 execution-time suggestion. Agents can suggest, never self-enable. */
public class CapabilityPacksTool implements Tool, SessionAware {
    private final CapabilityPackService service;
    private volatile String sessionKey = "";

    public CapabilityPacksTool(CapabilityPackService service) { this.service = service; }

    @Override public String name() { return "capability_packs"; }

    @Override public String description() {
        return "当当前任务明确适合某个能力包时，可建议用户启用（action='suggest', id, reason）。"
                + "只能在存在该包、未启用且确有相关任务时建议；不得自行启用或重复建议。";
    }

    @Override public Map<String, Object> parameters() {
        return Map.of("type", "object", "properties", Map.of(
                "action", Map.of("type", "string", "enum", List.of("suggest")),
                "id", Map.of("type", "string"),
                "reason", Map.of("type", "string", "description", "说明命中当前任务的哪一部分")),
                "required", List.of("action", "id"));
    }

    @Override public void setSessionKey(String key) { sessionKey = key == null ? "" : key; }

    @Override public String execute(Map<String, Object> args) throws ToolException {
        if (!"suggest".equals(args.get("action"))) throw new IllegalArgumentException("仅支持 action=suggest");
        if (!sessionKey.startsWith("web:")) return "当前通道不支持执行中能力包推荐。";
        String id = args.get("id") instanceof String value ? value : "";
        var pack = service.getRegistry().find(id).orElse(null);
        if (pack == null || !"published".equals(pack.manifest().getStatus())) return "能力包不存在或尚未发布。";
        if (CapabilityPackScope.current().loadedPacks().stream().anyMatch(item -> item.manifest().getId().equals(id))) {
            return "该能力包已在本轮启用，无需重复建议。";
        }
        var current = service.sessionsForSuggestion(sessionKey);
        if (current.stream().anyMatch(item -> item.pack().manifest().getId().equals(id))) {
            return "该能力包已在发送前推荐，请勿重复建议。";
        }
        String reason = args.get("reason") instanceof String value && !value.isBlank()
                ? value.trim().substring(0, Math.min(300, value.trim().length())) : "当前任务与该能力包领域相关";
        service.offerSuggestion(sessionKey, id, reason);
        return "已向用户提交能力包建议，需用户确认后下一轮生效；当前轮不会自动启用。";
    }
}
