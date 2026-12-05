package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.session.SessionMetadata;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §15.1 DailyDiaryScopeTest：日记只复盘 Web 主对话。
 *
 * <p>排除项逐条覆盖需求 §5.1 / §11.2 列出的非 Web 来源。</p>
 */
class DailyDiaryScopeTest {

    private static SessionMetadata metadata(String source, String group) {
        SessionMetadata metadata = new SessionMetadata();
        metadata.setSource(source);
        metadata.setConversationGroup(group);
        return metadata;
    }

    @Test
    void acceptsPlainWebMainChat() {
        assertTrue(WebMainChatScope.isWebMainChat("web:default", null));
        assertTrue(WebMainChatScope.isWebMainChat("web:1757000000000", null));
    }

    @Test
    void acceptsWebMainChatBoundToExpertIdentity() {
        // 需求 §5.1：选择专家身份后的 Web 主对话仍然属于日记范围
        SessionMetadata expert = metadata(SessionMetadata.SOURCE_WEB,
                SessionMetadata.GROUP_EXPERT_TEAM);
        expert.setExpertId("security-expert");
        assertTrue(WebMainChatScope.isWebMainChat("web:1757000000001", expert));
    }

    @Test
    void rejectsBotTeamAgentAndSystemSessions() {
        assertFalse(WebMainChatScope.isWebMainChat("cron-daily", null), "cron");
        assertFalse(WebMainChatScope.isWebMainChat("cron:daily", null), "cron colon form");
        assertFalse(WebMainChatScope.isWebMainChat("heartbeat:default", null), "heartbeat");
        assertFalse(WebMainChatScope.isWebMainChat("subagent:task-1", null), "subagent");
        assertFalse(WebMainChatScope.isWebMainChat("agent:reviewer", null), "agent private chat");
        assertFalse(WebMainChatScope.isWebMainChat("team:flow", null), "team group chat");
        assertFalse(WebMainChatScope.isWebMainChat("collab:planner", null), "collaboration");
        assertFalse(WebMainChatScope.isWebMainChat("qqbot:12345:private:678", null), "bot channel");
        assertFalse(WebMainChatScope.isWebMainChat("channel:abc", null), "generic channel");
        assertFalse(WebMainChatScope.isWebMainChat("system:maintenance", null), "system");
    }

    @Test
    void rejectsWebScopedTeamAndTestSessions() {
        // 团队群聊的共享会话按约定使用 web:team-* 键
        assertFalse(WebMainChatScope.isWebMainChat("web:team-alpha", null));
        assertFalse(WebMainChatScope.isWebMainChat("web:test-smoke-1", null));
        assertFalse(WebMainChatScope.isWebMainChat("web:system-test-2", null));
    }

    @Test
    void rejectsSessionsWhoseMetadataSaysTheyAreNotWeb() {
        assertFalse(WebMainChatScope.isWebMainChat("web:x",
                metadata(SessionMetadata.SOURCE_CHANNEL, SessionMetadata.GROUP_BOT_CHANNEL)));
        assertFalse(WebMainChatScope.isWebMainChat("web:y",
                metadata(SessionMetadata.SOURCE_SYSTEM, null)));
        assertFalse(WebMainChatScope.isWebMainChat("web:z",
                metadata(SessionMetadata.SOURCE_WEB, SessionMetadata.GROUP_BOT_CHANNEL)));
    }

    @Test
    void rejectsBlankAndNonWebKeys() {
        assertFalse(WebMainChatScope.isWebMainChat(null, null));
        assertFalse(WebMainChatScope.isWebMainChat("", null));
        assertFalse(WebMainChatScope.isWebMainChat("cli:local", null));
    }

    @Test
    void requestedScopeIsRecordedButNeverHonoured() {
        // 服务端固定策略：前端传什么范围都不改变实际范围，原始值只用于审计留痕
        assertEquals("ALL_CHANNELS", WebMainChatScope.requestedScopeForAudit("ALL_CHANNELS"));
        assertEquals(WebMainChatScope.SCOPE_WEB_MAIN_CHAT_ONLY,
                WebMainChatScope.requestedScopeForAudit(null));
        assertEquals(WebMainChatScope.SCOPE_WEB_MAIN_CHAT_ONLY,
                WebMainChatScope.requestedScopeForAudit("  "));
    }
}
