package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 续写边界去重（需求 §7.7）：只在找到可靠重叠时丢弃前缀，找不到不误删。
 */
@DisplayName("续写边界去重")
class ContinuationDeduplicatorTest {

    @Test
    @DisplayName("重复上一段结尾时丢弃重复前缀")
    void stripsRepeatedPrefix() {
        String previous = "第一段内容。第二段内容到此为止，接下来要讲的是";
        String continuation = "接下来要讲的是第三段内容。";
        ContinuationDeduplicator.Result result = ContinuationDeduplicator.strip(previous, continuation);
        assertTrue(result.dedupApplied());
        assertEquals("第三段内容。", result.content());
        assertEquals("接下来要讲的是".length(), result.strippedChars());
    }

    @Test
    @DisplayName("找不到可靠重叠时不删除任何内容")
    void keepsContentWithoutReliableOverlap() {
        String previous = "前面的内容到此结束。";
        String continuation = "完全不同的新段落，从另一个角度继续说明。";
        ContinuationDeduplicator.Result result = ContinuationDeduplicator.strip(previous, continuation);
        assertFalse(result.dedupApplied());
        assertEquals(continuation, result.content());
        assertEquals(0, result.strippedChars());
    }

    @Test
    @DisplayName("过短的重叠（如单个标点）不算可靠重叠")
    void ignoresTooShortOverlap() {
        String previous = "结论如下：";
        String continuation = "：这是接着写的内容";
        ContinuationDeduplicator.Result result = ContinuationDeduplicator.strip(previous, continuation);
        assertFalse(result.dedupApplied(), "1 个字符的重叠不能算可靠重叠");
        assertEquals(continuation, result.content());
    }

    @Test
    @DisplayName("空输入安全：无前文/无续写都直接返回")
    void handlesEmptyInputs() {
        assertEquals("", ContinuationDeduplicator.strip("前文", "").content());
        assertFalse(ContinuationDeduplicator.strip("前文", null).dedupApplied());
        assertEquals("续写", ContinuationDeduplicator.strip(null, "续写").content());
        assertEquals("续写", ContinuationDeduplicator.strip("", "续写").content());
    }

    @Test
    @DisplayName("长文本只在窗口内比较（各取 4096 字符），且不整段吞掉")
    void comparesWithinWindowOnly() {
        StringBuilder previous = new StringBuilder();
        previous.append("A".repeat(5000));
        previous.append("这是尾部要被续写的句子。");
        String continuation = "这是尾部要被续写的句子。后面还有新内容。";
        ContinuationDeduplicator.Result result = ContinuationDeduplicator.strip(previous.toString(), continuation);
        assertTrue(result.dedupApplied());
        assertEquals("后面还有新内容。", result.content());
        assertEquals("这是尾部要被续写的句子。".length(), result.strippedChars());
    }

    @Test
    @DisplayName("最长重叠优先：更长的公共片段被完整识别")
    void picksLongestOverlap() {
        // "abcdef" 的后缀与 "defg" 的前缀最长公共部分是 "def"
        assertEquals(3, ContinuationDeduplicator.longestOverlap("abcdef", "defg"));
        assertEquals(0, ContinuationDeduplicator.longestOverlap("abc", "xyz"));
        assertEquals(3, ContinuationDeduplicator.longestOverlap("aaa", "aaa"));
    }
}
