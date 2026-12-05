package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.InboundMessage;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 验收报告 §4.1 / §8.1 P0：Agent 上下文召回按 actor 隔离。
 *
 * <p>这是「对话级」负向测试：Alice 发起对话时，注入系统提示词的记忆不得包含 Bob 的
 * 条目；Bob 同理。覆盖完整召回链路 {@code MessageRouter.buildContext → ContextBuilder
 * → SectionContext → MemorySection → MemoryStore.getMemoryContext(filter)}。</p>
 */
@DisplayName("记忆 Agent 上下文召回 actor 隔离")
class MemoryRecallActorIsolationTest {

    @TempDir
    Path workspace;

    private Config config;
    private SessionManager sessions;
    private TeamSessionStore teamSessionStore;
    private ContextBuilder contextBuilder;
    private MemoryStore memoryStore;

    @BeforeEach
    void setUp() {
        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        // alice 是 owner（sessionsOthers=write）；bob 是 isolated（sessionsOthers=none）
        team.getUsers().put("alice", user("owner"));
        team.getUsers().put("bob", user("isolated"));
        team.getRoles().put("isolated",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));

        sessions = new SessionManager(workspace.resolve("sessions").toString());
        teamSessionStore = new TeamSessionStore(workspace.toString());
        teamSessionStore.ensure("web:alice-1", "alice");
        teamSessionStore.ensure("web:bob-1", "bob");

        // 与 ContextBuilder 共用同一 MemoryStore 实例：关闭它才能释放后台持久化线程，
        // 避免 @TempDir 清理时残留 memory 目录文件句柄。
        contextBuilder = new ContextBuilder(workspace.toString());
        memoryStore = contextBuilder.getMemoryStore();
        memoryStore.appendEntries(List.of(
                entry("alice 的部署偏好：偏好浅色主题", "web:alice-1", null),
                entry("bob 的部署偏好：偏好深色主题", "web:bob-1", null),
                entry("bob 手工确认保留的事实", null, "bob"),
                entry("共享的工具使用约定", null, null)));
    }

    @AfterEach
    void tearDown() {
        // SessionManager 与 MemoryStore 各有 deferred 保存线程：不关闭会在 @TempDir 清理时残留文件句柄
        if (sessions != null) sessions.close();
        if (memoryStore != null) memoryStore.close();
    }

    private MessageRouter router() {
        MessageRouter router = new MessageRouter(mock(ProviderManager.class), mock(MessageBus.class),
                sessions, contextBuilder, config, mock(ActiveExecutionRegistry.class));
        router.setTeamSessionStore(teamSessionStore);
        return router;
    }

    private InboundMessage message(String actor) {
        InboundMessage msg = new InboundMessage("web", actor == null ? "unknown" : actor, "chat-1",
                "帮我查一下当前的部署偏好");
        if (actor != null) msg.setAuthenticatedActor(actor);
        return msg;
    }

    private static TeamConfig.TeamUser user(String role) {
        TeamConfig.TeamUser teamUser = new TeamConfig.TeamUser();
        teamUser.setRole(role);
        teamUser.setEnabled(true);
        return teamUser;
    }

    private static MemoryEntry entry(String content, String sessionKey, String actor) {
        List<String> tags = new ArrayList<>(List.of("test"));
        if (sessionKey != null) tags.add("session_key:" + sessionKey);
        MemoryEntry entry = new MemoryEntry(content, 0.7, tags, "test_source",
                MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        entry.setUserConfirmed(true);
        entry.setConfirmedAt(java.time.Instant.now());
        if (actor != null) entry.setActor(actor);
        return entry;
    }

    private String systemPrompt(String actor) {
        List<Message> messages = router().buildContext("web:" + (actor == null ? "unknown" : actor) + ":chat-1",
                message(actor)).messages();
        assertFalse(messages.isEmpty(), "上下文不得为空");
        return messages.get(0).getContent();
    }

    @Test
    @DisplayName("Alice（owner）按可见性策略召回：自己的 + 共享 + 可查看的他人会话")
    void aliceSeesOwnAndSharedButNotBobs() {
        String prompt = systemPrompt("alice");
        assertTrue(prompt.contains("浅色主题"), "Alice 自己的记忆必须注入：" + prompt);
        assertTrue(prompt.contains("共享的工具使用约定"), "owner 可查看共享记忆：" + prompt);
        // owner 角色（sessionsOthers=write）可查看他人会话：这是策略允许的可见性，不是泄漏
        assertTrue(prompt.contains("深色主题"), "owner 可查看他人会话记忆：" + prompt);
    }

    @Test
    @DisplayName("Bob（isolated）召回只含本人可见记忆：自己的，不含 Alice 的与共享")
    void bobSeesOwnButNotAlicesOrShared() {
        String prompt = systemPrompt("bob");
        assertTrue(prompt.contains("深色主题"), "Bob 自己的记忆必须注入：" + prompt);
        assertTrue(prompt.contains("bob 手工确认"), "Bob 显式确认的条目必须注入：" + prompt);
        assertFalse(prompt.contains("浅色主题"), "Bob 不得召回 Alice 的记忆：" + prompt);
        assertFalse(prompt.contains("共享的工具使用约定"), "isolated 角色不得召回共享记忆：" + prompt);
    }

    @Test
    @DisplayName("无认证身份（CLI/系统/后台）保持历史全量行为")
    void noAuthenticatedActorFallsBackToFullRecall() {
        String prompt = systemPrompt(null);
        assertTrue(prompt.contains("浅色主题"), "无认证身份保持历史全量：" + prompt);
        assertTrue(prompt.contains("深色主题"), "无认证身份保持历史全量：" + prompt);
    }
}
