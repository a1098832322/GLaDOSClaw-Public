package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.Session;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RetryTurnGuardTest {
    @Test void onlyLatestTurnCanBeRetriedAndReplacementKeepsUserAndIdentity() {
        Session session = new Session("web:test");
        Message user = Message.user("原始问题");
        Message old = Message.assistant("部分回复");
        session.addFullMessage(user); session.addFullMessage(old);
        var target = RetryTurnGuard.check(session, old.getMessageId());
        assertEquals(user.getMessageId(), target.user().getMessageId());
        session.replaceMessage(old.getMessageId(), Message.assistant("新的完整回复"));
        assertEquals(2, session.getMessages().size());
        assertEquals(1, session.getMessages().stream().filter(m -> "user".equals(m.getRole())).count());
        assertEquals(old.getMessageId(), session.getMessages().get(1).getMessageId());
        assertEquals("新的完整回复", session.getMessages().get(1).getContent());
        session.addFullMessage(Message.user("下一轮"));
        assertThrows(IllegalArgumentException.class, () -> RetryTurnGuard.check(session, old.getMessageId()));
    }
    @Test void toolAmbiguousTurnIsNeverSilentlyReplayed() {
        Session session = new Session("web:test");
        session.addFullMessage(Message.user("执行命令"));
        Message old = Message.assistant("处理中"); old.setStreamStatus(Message.STREAM_STATUS_TOOL_AMBIGUOUS);
        session.addFullMessage(old);
        assertThrows(IllegalStateException.class, () -> RetryTurnGuard.check(session, old.getMessageId()));
        assertEquals("处理中", session.getMessages().get(1).getContent());
    }
}
