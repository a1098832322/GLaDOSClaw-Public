package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 聊天与生图的执行上下文隔离（需求 §14 FR-12.3）。
 *
 * <p>两种模式共用同一条历史时间线（展示/归档/权限），但普通聊天 LLM 上下文
 * <b>不得</b>包含生图消息及其提示词与图片；跨模式引用只能由用户显式选择。</p>
 */
@DisplayName("聊天与生图执行上下文隔离")
class MessageRouterContextIsolationTest {

    @TempDir
    Path workspace;

    private MessageRouter router(SessionManager sessions) {
        return new MessageRouter(mock(ProviderManager.class), mock(MessageBus.class), sessions,
                mock(ContextBuilder.class), Config.defaultConfig(), mock(ActiveExecutionRegistry.class));
    }

    @Test
    @DisplayName("生图模式消息不进入聊天 LLM 上下文，聊天消息照常保留")
    void imageModeMessagesAreExcludedFromChatContext() {
        SessionManager sessions = new SessionManager(workspace.toString());
        String key = "web:isolate-1";

        sessions.addFullMessage(key, Message.user("帮我写一段说明"));
        Message chatReply = new Message("assistant", "这是聊天回复");
        chatReply.setMode(Message.MODE_CHAT);
        sessions.addFullMessage(key, chatReply);

        Message imageMessage = new Message("assistant", "一只戴墨镜的橘猫");
        imageMessage.setMode(Message.MODE_IMAGE);
        imageMessage.setImagePrompt("一只戴墨镜的橘猫");
        imageMessage.setImagePromptOriginal("一只戴墨镜的橘猫");
        imageMessage.setImages(List.of("uploads/generated-images/a.png"));
        sessions.addFullMessage(key, imageMessage);

        Message editMessage = new Message("assistant", "只改背景");
        editMessage.setMode(Message.MODE_IMAGE_EDIT);
        sessions.addFullMessage(key, editMessage);

        Message legacy = new Message("assistant", "旧会话消息（无模式字段）");
        sessions.addFullMessage(key, legacy);

        List<Message> context = router(sessions).chatHistoryForContext(key);

        assertEquals(3, context.size(), context.toString());
        assertTrue(context.stream().anyMatch(m -> "帮我写一段说明".equals(m.getContent())));
        assertTrue(context.stream().anyMatch(m -> "这是聊天回复".equals(m.getContent())));
        assertTrue(context.stream().anyMatch(m -> "旧会话消息（无模式字段）".equals(m.getContent())),
                "旧会话没有模式字段，必须按聊天消息处理");
        assertTrue(context.stream().noneMatch(m -> "一只戴墨镜的橘猫".equals(m.getContent())),
                "生图提示词不得注入聊天上下文");
        assertTrue(context.stream().noneMatch(m -> "只改背景".equals(m.getContent())),
                "修图提示词不得注入聊天上下文");
        assertTrue(context.stream().noneMatch(m -> m.getImages() != null && !m.getImages().isEmpty()),
                "生图图片不得注入聊天上下文");

        // 完整历史仍保留生图消息：隔离的是执行上下文，不是历史时间线
        assertEquals(5, sessions.getHistory(key).size());
    }
}
