package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.Session;

import java.nio.file.Path;
import java.nio.file.Paths;

/** 统一解析会话工作空间；未指定时回落到全局默认工作空间。 */
public final class ConversationWorkspaceResolver {
    private ConversationWorkspaceResolver() {}

    public static String resolve(Config config, Session session) {
        if (session != null && session.getMetadata() != null) {
            String selected = session.getMetadata().getWorkspacePath();
            if (selected != null && !selected.isBlank()) return selected;
        }
        return config.getWorkspacePath();
    }

    public static String normalizeDefault(Config config) {
        return Path.of(config.getWorkspacePath()).toAbsolutePath().normalize().toString();
    }

    public static String normalizeForComparison(String path) {
        return Paths.get(path).toAbsolutePath().normalize().toString();
    }
}
