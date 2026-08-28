package com.zl.ai.gladosclaw.tools;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Central pre-execution policy hook for core, plugin, MCP and skill tools. */
public final class ToolSecurityPolicy {
    private final Set<String> deniedTools = ConcurrentHashMap.newKeySet();
    private volatile int maxArgumentCharacters = 256_000;

    public static ToolSecurityPolicy permissive() { return new ToolSecurityPolicy(); }
    public ToolSecurityPolicy deny(String toolName) { if (toolName != null) deniedTools.add(toolName); return this; }
    public ToolSecurityPolicy maxArgumentCharacters(int max) { maxArgumentCharacters = Math.max(1024, max); return this; }

    public void check(String toolName, Map<String, Object> args) throws ToolException {
        if (deniedTools.contains(toolName)) throw new ToolException("工具未获授权: " + toolName);
        if (args == null) return;
        long size = args.toString().length();
        if (size > maxArgumentCharacters) throw new ToolException("工具参数超过安全上限");
    }
}
