package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("MessageRouter Stop hook 后引用重收口（§17 KB-06）")
class MessageRouterKnowledgeCitationTest {

    private static final String CITATION = "工作相关 › 安全审查报告";

    private static KnowledgeCitationSupport.Source source() {
        return new KnowledgeCitationSupport.Source(1, CITATION, "");
    }

    @Test
    @DisplayName("hook 替换回答后丢失的编号来源列表被重新追加")
    void reappliesCitationsWhenHookReplacedResponse() {
        String replaced = "回答已被 Stop hook 替换。";

        String result = MessageRouter.reapplyKnowledgeCitations(replaced, List.of(source()));

        assertTrue(result.startsWith(replaced), "替换后的正文必须保留");
        assertTrue(result.contains("**参考来源**"), result);
        assertTrue(result.contains("1. " + CITATION), result);
    }

    @Test
    @DisplayName("已带 **参考来源** 的替换回答不重复追加")
    void doesNotDuplicateExistingReferenceList() {
        String replaced = "回答。[1]\n\n**参考来源**\n\n1. " + CITATION;

        String result = MessageRouter.reapplyKnowledgeCitations(replaced, List.of(source()));

        assertEquals(replaced, result);
    }

    @Test
    @DisplayName("正文已有 [1] 时仍补上编号图例")
    void appendsReferenceListEvenWhenBodyAlreadyNumbered() {
        String replaced = "回答。[1]";

        String result = MessageRouter.reapplyKnowledgeCitations(replaced, List.of(source()));

        assertTrue(result.startsWith(replaced), result);
        assertTrue(result.contains("**参考来源**"), result);
        assertTrue(result.contains("1. " + CITATION), result);
    }

    @Test
    @DisplayName("中断/预算/降级抑制时来源为空，不追加")
    void noOpWithoutCitations() {
        String replaced = "⚠️ 任务已被用户中断。";

        assertEquals(replaced, MessageRouter.reapplyKnowledgeCitations(replaced, List.of()));
        assertEquals(replaced, MessageRouter.reapplyKnowledgeCitations(replaced, null));
        assertFalse(MessageRouter.reapplyKnowledgeCitations(replaced, List.of()).contains("来源"));
    }
}
