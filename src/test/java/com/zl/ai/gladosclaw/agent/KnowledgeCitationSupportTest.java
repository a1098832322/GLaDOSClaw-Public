package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("知识库编号引用兜底（§16 S-1）测试")
class KnowledgeCitationSupportTest {

    private static final String CITATION_A = "工作相关 › 安全审查报告";
    private static final String CITATION_B = "工作相关 › 接口说明";

    private static final String QUOTE = "这是一段来自知识库的原文内容";
    private static final String QUOTED = "“" + QUOTE + "”";

    private static KnowledgeCitationSupport.Source source(int number, String citation) {
        return new KnowledgeCitationSupport.Source(number, citation, "");
    }

    private static KnowledgeCitationSupport.Source source(int number, String citation, String excerpt) {
        return new KnowledgeCitationSupport.Source(number, citation, excerpt);
    }

    @Test
    @DisplayName("模型未标注时仍追加 **参考来源** 与编号列表")
    void appendsReferenceListWhenModelDidNotCite() {
        String answer = "该方法恒返回 false，校验从未生效。";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A)), null);

        assertTrue(result.startsWith(answer), "原有内容必须完整保留");
        assertTrue(result.contains("**参考来源**"), result);
        assertTrue(result.contains("回答未必逐条使用"), "兜底只能声明检索命中，不能宣称已引用");
        assertTrue(result.contains("1. " + CITATION_A), result);
    }

    @Test
    @DisplayName("旧式文本标记 [来源：X] 转成 [1]")
    void convertsLegacyMarkerToNumber() {
        String answer = "结论。[来源：" + CITATION_A + "]";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A), source(2, CITATION_B)), null);

        assertTrue(result.contains("结论。[1]"), result);
        assertFalse(result.contains("[来源：" + CITATION_A + "]"), result);
        assertTrue(result.contains("1. " + CITATION_A), result);
        assertTrue(result.contains("2. " + CITATION_B), result);
    }

    @Test
    @DisplayName("多来源文本标记 [来源：A；B] 转成 [1][2]")
    void convertsMultipleLegacyMarkersToConsecutiveNumbers() {
        String answer = "结论。[来源：" + CITATION_A + "；" + CITATION_B + "]";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A), source(2, CITATION_B)), null);

        assertTrue(result.contains("结论。[1][2]"), result);
    }

    @Test
    @DisplayName("未知来源 marker 原样保留")
    void keepsUnknownLegacyMarker() {
        String answer = "结论。[来源：未知文档]";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A)), null);

        assertTrue(result.contains("[来源：未知文档]"), result);
        assertTrue(result.contains("1. " + CITATION_A), result);
    }

    @Test
    @DisplayName("KB-02：不同 citation 的文本标记原样保留，已知 citation 转数字")
    void legacyMarkerBoundaryUsesExactCitationMatch() {
        String unknown = "结论。[来源：文档甲补充篇]";
        assertEquals(unknown, KnowledgeCitationSupport.ensureCitations(
                unknown, List.of(source(1, "文档甲")), null).substring(0, unknown.length()));

        String known = "结论。[来源：文档甲]";
        String converted = KnowledgeCitationSupport.ensureCitations(
                known, List.of(source(1, "文档甲")), null);
        assertTrue(converted.contains("结论。[1]"), converted);
    }

    @Test
    @DisplayName("唯一来源的明确引述在段末注入 [1]")
    void injectsCitationForUniqueQuotedExcerpt() {
        String answer = "前文。" + QUOTED + "后文。";

        String result = KnowledgeCitationSupport.ensureCitations(answer, List.of(
                source(1, "kb › 甲", "摘录开头" + QUOTE + "摘录结尾"),
                source(2, "kb › 乙", "另一段完全无关的内容")), null);

        assertTrue(result.contains("后文。[1]"), result);
        assertTrue(result.startsWith(answer), "注入只能追加标记，不能改写原文");
    }

    @Test
    @DisplayName("多个来源都包含同一引述时不注入，避免误归属")
    void skipsInjectionWhenMultipleSourcesContainQuote() {
        String answer = "前文。" + QUOTED + "后文。";

        String result = KnowledgeCitationSupport.ensureCitations(answer, List.of(
                source(1, "kb › 甲", "甲摘录" + QUOTE),
                source(2, "kb › 乙", "乙摘录" + QUOTE)), null);

        assertFalse(result.contains("后文。[1]"), result);
        assertFalse(result.contains("后文。[2]"), result);
    }

    @Test
    @DisplayName("段落已有 [1] 时不重复注入")
    void doesNotInjectIntoParagraphWithExistingNumber() {
        String answer = "结论。[1] 另引述" + QUOTED + "。";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, "kb › 甲", QUOTE)), null);

        assertTrue(result.startsWith(answer), "已有编号的段落应整体跳过: " + result);
    }

    @Test
    @DisplayName("代码围栏内不注入")
    void doesNotInjectInsideCodeFence() {
        String answer = "```\n" + QUOTED + "\n```";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, "kb › 甲", QUOTE)), null);

        assertTrue(result.startsWith(answer), "代码块内容不能被改写: " + result);
    }

    @Test
    @DisplayName("即使全部已标注也追加编号列表图例")
    void appendsReferenceListEvenWhenAllCited() {
        String answer = "结论。[1]";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A)), null);

        assertTrue(result.startsWith(answer), result);
        assertEquals(1, countOccurrences(result, "**参考来源**"), result);
        assertTrue(result.contains("1. " + CITATION_A), result);
    }

    @Test
    @DisplayName("已含 **参考来源** 时不重复追加")
    void doesNotDuplicateReferenceList() {
        String answer = "结论。[1]\n\n**参考来源**\n\n1. 已有列表";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A)), null);

        assertEquals(answer, result);
        assertEquals(1, countOccurrences(result, "**参考来源**"), result);
    }

    @Test
    @DisplayName("流式模式只补发来源列表一次，不重复正文")
    void emitsOnlyBlockInStreamMode() {
        List<String> emitted = new ArrayList<>();
        String answer = "该方法恒返回 false。";

        String result = KnowledgeCitationSupport.ensureCitations(
                answer, List.of(source(1, CITATION_A)), emitted::add);

        assertEquals(1, emitted.size(), "只应补发一次");
        String chunk = emitted.get(0);
        assertFalse(chunk.contains(answer), "不能重复正文");
        assertTrue(chunk.contains("**参考来源**"), chunk);
        assertTrue(chunk.contains("1. " + CITATION_A), chunk);
        assertEquals(answer + chunk, result, "返回值与补发内容应一致");
    }

    @Test
    @DisplayName("没有命中来源时不做任何改动")
    void keepsAnswerWhenNoSources() {
        String answer = "这是闲聊。";

        assertEquals(answer, KnowledgeCitationSupport.ensureCitations(
                answer, List.<KnowledgeCitationSupport.Source>of(), null));
        assertEquals(answer, KnowledgeCitationSupport.ensureCitations(
                answer, (List<KnowledgeCitationSupport.Source>) null, null));
    }

    @Test
    @DisplayName("空回答保持原样，不追加空区块")
    void keepsEmptyAnswer() {
        assertNull(KnowledgeCitationSupport.ensureCitations(
                null, List.of(source(1, CITATION_A)), null));
        assertEquals("", KnowledgeCitationSupport.ensureCitations(
                "", List.of(source(1, CITATION_A)), null));
    }

    @Test
    @DisplayName("旧 API 委托：字符串来源转成编号列表")
    void legacyStringApiStillAppendsNumberedList() {
        String result = KnowledgeCitationSupport.ensureCitations(
                "结论。", java.util.Arrays.asList(null, "", "  ", CITATION_A), null);

        assertTrue(result.contains("1. " + CITATION_A), result);
        assertFalse(result.contains("0. "), "空条目不应产生空来源: " + result);
    }

    @Test
    @DisplayName("异常不影响原回答")
    void neverThrows() {
        // 传一个会在遍历时抛异常的集合，验证兜底失败时原样返回
        List<String> broken = new ArrayList<String>() {
            @Override
            public java.util.Iterator<String> iterator() {
                throw new IllegalStateException("boom");
            }
        };

        String answer = "结论。";
        String result = KnowledgeCitationSupport.ensureCitations(answer, broken, null);

        assertSame(answer, result, "兜底失败必须原样返回，不能让对话报错");
    }

    @Test
    @DisplayName("FR-R02 身份键不同的同名来源各占一条，各显示自己的路径")
    void groupsByIdentityKeyNotDisplayCitation() {
        String result = KnowledgeCitationSupport.ensureCitations(
                "结论。",
                List.of(new KnowledgeCitationSupport.Source(1, "kb › a/README.md", "甲段", "kb › doc_a"),
                        new KnowledgeCitationSupport.Source(1, "kb › b/README.md", "乙段", "kb › doc_b")),
                null);

        assertTrue(result.contains("1. kb › a/README.md"), result);
        assertTrue(result.contains("2. kb › b/README.md"), result);
    }

    @Test
    @DisplayName("同一身份键的多个分段合并为一条来源")
    void mergesSourcesWithSameIdentityKey() {
        String result = KnowledgeCitationSupport.ensureCitations(
                "结论。",
                List.of(new KnowledgeCitationSupport.Source(1, "kb › a/README.md", "甲段", "kb › doc_a"),
                        new KnowledgeCitationSupport.Source(1, "kb › a/README.md", "乙段", "kb › doc_a")),
                null);

        assertEquals(1, countOccurrences(result, "1. kb › a/README.md"), result);
        assertFalse(result.contains("2. "), result);
    }

    @Test
    @DisplayName("旧调用方无身份键：按 citation 归组，行为与改造前一致")
    void legacySourcesWithoutIdentityGroupByCitation() {
        String result = KnowledgeCitationSupport.ensureCitations(
                "结论。",
                List.of(source(1, CITATION_A, "甲段"), source(2, CITATION_A, "乙段")), null);

        assertEquals(1, countOccurrences(result, "1. " + CITATION_A), result);
        assertFalse(result.contains("2. " + CITATION_A),
                "无身份键时同名来源仍按展示 citation 合并: " + result);
    }

    private static int countOccurrences(String text, String target) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(target, index)) >= 0) {
            count++;
            index += target.length();
        }
        return count;
    }
}
