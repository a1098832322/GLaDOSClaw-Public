package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.plugin.PluginEntry;
import com.zl.ai.gladosclaw.plugin.PluginManager;

import java.util.Collection;
import java.util.Map;

/**
 * 插件管理工具，赋予 Agent 查询和管理插件的能力。
 *
 * 支持的操作：
 * - list: 列出所有已发现的插件及其状态
 * - enable: 启用指定插件
 * - disable: 禁用指定插件
 */
public class PluginTool implements Tool {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    private final PluginManager pluginManager;

    public PluginTool(PluginManager pluginManager) {
        this.pluginManager = pluginManager;
    }

    @Override
    public String name() {
        return "plugin";
    }

    @Override
    public String description() {
        return "管理 OpenClaw 插件（list/enable/disable）。支持列出已安装插件、启用或禁用指定插件。";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "action", Map.of(
                    "type", "string",
                    "description", "操作类型：list（列出插件）、enable（启用插件）、disable（禁用插件）",
                    "enum", java.util.List.of("list", "enable", "disable")
                ),
                "plugin_id", Map.of(
                    "type", "string",
                    "description", "插件 ID（enable/disable 时必填）"
                )
            ),
            "required", java.util.List.of("action")
        );
    }

    @Override
    public String execute(Map<String, Object> args) {
        String action = (String) args.getOrDefault("action", "list");
        String pluginId = (String) args.get("plugin_id");

        return switch (action) {
            case "list" -> listPlugins();
            case "enable" -> togglePlugin(pluginId, true);
            case "disable" -> togglePlugin(pluginId, false);
            default -> "未知操作: " + action + "，支持 list/enable/disable";
        };
    }

    private String listPlugins() {
        Collection<PluginEntry> plugins = pluginManager.listAll();
        if (plugins.isEmpty()) return "暂无已安装的插件。将插件放入 workspace/plugins/ 目录后可使用 scan 发现。";

        StringBuilder sb = new StringBuilder("已安装的插件：\n");
        for (PluginEntry p : plugins) {
            sb.append("- ").append(p.getDisplayName())
              .append(" (").append(p.getId()).append(")")
              .append(" v").append(p.getVersion())
              .append(" [" + p.getTypeLabel() + "]")
              .append(" — ").append(p.getState().name().toLowerCase());
            if (p.isBridged()) sb.append(" (Node.js)");
            if (p.getError() != null) sb.append(" 错误: ").append(p.getError());
            sb.append("\n");
        }
        return sb.toString();
    }

    private String togglePlugin(String pluginId, boolean enable) {
        if (pluginId == null || pluginId.isBlank()) {
            return "错误: 需要提供 plugin_id";
        }
        PluginEntry entry = pluginManager.get(pluginId);
        if (entry == null) {
            return "未找到插件: " + pluginId;
        }
        boolean ok = enable ? pluginManager.enable(pluginId) : pluginManager.disable(pluginId);
        if (ok) {
            return "插件 " + pluginId + " 已" + (enable ? "启用" : "禁用");
        }
        return "操作失败: " + (entry.getError() != null ? entry.getError() : "未知错误");
    }
}
