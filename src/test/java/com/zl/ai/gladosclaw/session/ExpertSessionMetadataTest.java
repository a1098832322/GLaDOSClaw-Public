package com.zl.ai.gladosclaw.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 专家身份会话元数据契约测试（需求 §9、§17.1 ExpertIdentityMetadataTest）。
 *
 * <p>覆盖三件事：metadata 随 Session 序列化/反序列化、老 Session JSON 无
 * metadata 字段时按普通会话处理、expert_team 分组字段完整持久化。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ExpertSessionMetadataTest</pre>
 */
@DisplayName("专家身份会话元数据契约测试")
class ExpertSessionMetadataTest {

    private static ObjectMapper mapper() {
        // 与 SessionManager 相同的 mapper 形态：JavaTimeModule，不关闭未知属性容错
        return new ObjectMapper().registerModule(new JavaTimeModule());
    }

    @Test
    @DisplayName("绑定专家身份的 metadata 完整序列化并回读")
    void roundTripWithExpertIdentity() throws Exception {
        Session session = new Session("web:1727251200000");
        SessionMetadata metadata = new SessionMetadata();
        metadata.setSource(SessionMetadata.SOURCE_WEB);
        metadata.setConversationGroup(SessionMetadata.GROUP_EXPERT_TEAM);
        metadata.setExpertId("security-expert");
        metadata.setExpertNameSnapshot("安全专家");
        metadata.setExpertConfigVersion("1727251200000");
        metadata.setCreatedFrom(SessionMetadata.CREATED_FROM_EXPERT_CARD);
        metadata.setTitle("安全专家 · 沙箱审查");
        metadata.setWorkspacePath("/Users/test/project");
        session.setMetadata(metadata);

        ObjectMapper mapper = mapper();
        String json = mapper.writeValueAsString(session);
        Session restored = mapper.readValue(json, Session.class);

        assertTrue(restored.getMetadata().hasExpertIdentity());
        assertEquals(SessionMetadata.GROUP_EXPERT_TEAM, restored.getMetadata().getConversationGroup());
        assertEquals("security-expert", restored.getMetadata().getExpertId());
        assertEquals("安全专家", restored.getMetadata().getExpertNameSnapshot());
        assertEquals("1727251200000", restored.getMetadata().getExpertConfigVersion());
        assertEquals(SessionMetadata.CREATED_FROM_EXPERT_CARD, restored.getMetadata().getCreatedFrom());
        assertEquals("安全专家 · 沙箱审查", restored.getMetadata().getTitle());
        assertEquals("/Users/test/project", restored.getMetadata().getWorkspacePath());
    }

    @Test
    @DisplayName("老 Session JSON 没有 metadata 字段时按普通会话处理")
    void legacySessionJsonWithoutMetadata() throws Exception {
        String legacyJson = """
                {
                  "key": "web:1000",
                  "messages": [],
                  "summary": null,
                  "created": "2026-01-01T00:00:00Z",
                  "updated": "2026-01-01T00:00:00Z",
                  "revision": 0
                }
                """;
        Session restored = mapper().readValue(legacyJson, Session.class);

        assertNull(restored.getMetadata(), "老会话无 metadata，反序列化后应为 null");
        assertFalse(restored.getMetadata() != null && restored.getMetadata().hasExpertIdentity());
    }

    @Test
    @DisplayName("metadata 修改不会泄漏回写：getMetadata 返回副本")
    void metadataGetterReturnsDetachedCopy() {
        Session session = new Session("web:1001");
        SessionMetadata metadata = session.metadata();
        metadata.setExpertId("architect");

        SessionMetadata copy = session.getMetadata();
        copy.setExpertId("mutated");

        assertEquals("architect", session.getMetadata().getExpertId(), "外部修改副本不得污染会话内状态");
    }

    @Test
    @DisplayName("setMetadata(null) 清除专家身份绑定")
    void clearingMetadata() {
        Session session = new Session("web:1002");
        SessionMetadata metadata = new SessionMetadata();
        metadata.setExpertId("security-expert");
        session.setMetadata(metadata);
        assertTrue(session.getMetadata().hasExpertIdentity());

        session.setMetadata(null);
        assertNull(session.getMetadata());
    }
}
