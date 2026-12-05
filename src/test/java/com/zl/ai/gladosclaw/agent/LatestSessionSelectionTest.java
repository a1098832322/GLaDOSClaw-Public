package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** DR-07：最近会话按最后活跃时间选择，排除系统会话，空会话不参与。 */
class LatestSessionSelectionTest {

    @TempDir Path tempDir;

    private AgentRuntime runtime() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getAgent().setModel("test-model");
        return new AgentRuntime(config, new MessageBus(), null);
    }

    private void addMessage(SessionManager sessions, String key, long createdAt) {
        Message message = new Message("user", "content of " + key);
        message.setCreatedAt(createdAt);
        sessions.addFullMessage(key, message);
    }

    @Test
    void selectsMostRecentlyActiveSessionNotMostRecentlyCreated() {
        AgentRuntime runtime = runtime();
        SessionManager sessions = runtime.getSessionManager();
        long base = System.currentTimeMillis();

        // 旧会话创建更早，但最近仍活跃
        addMessage(sessions, "web:old-active", base - 60_000);
        addMessage(sessions, "web:old-active", base - 1_000);
        // 新会话创建更晚，但只是一个空壳
        sessions.getOrCreate("web:new-empty");

        assertEquals("web:old-active", runtime.findLatestSessionKey(),
                "selection must follow last activity, not creation identity");
    }

    @Test
    void heartbeatAndSystemSessionsAreExcluded() {
        AgentRuntime runtime = runtime();
        SessionManager sessions = runtime.getSessionManager();
        long base = System.currentTimeMillis();

        addMessage(sessions, "web:user", base - 5_000);
        // AI 主动检查/定时/子代理活动更近，但不得被选为分析对象
        addMessage(sessions, "heartbeat:default", base);
        addMessage(sessions, "cron:daily", base);
        addMessage(sessions, "subagent:1", base);

        assertEquals("web:user", runtime.findLatestSessionKey());
    }

    @Test
    void nonWebInteractiveChannelsAreEligible() {
        AgentRuntime runtime = runtime();
        SessionManager sessions = runtime.getSessionManager();
        long base = System.currentTimeMillis();

        addMessage(sessions, "cli:direct", base - 2_000);
        addMessage(sessions, "telegram:chat-1", base - 1_000);

        assertEquals("telegram:chat-1", runtime.findLatestSessionKey(),
                "external interactive channels must be eligible");
    }

    @Test
    void emptySessionsAreIgnoredAndNoSessionReturnsNull() {
        AgentRuntime runtime = runtime();
        SessionManager sessions = runtime.getSessionManager();
        assertNull(runtime.findLatestSessionKey(), "no sessions → null");

        sessions.getOrCreate("web:empty-only");
        assertNull(runtime.findLatestSessionKey(), "empty session must not be selected");
    }
}
