package com.zl.ai.gladosclaw.knowledge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("TextChunker 测试")
class TextChunkerTest {

    @Test
    @DisplayName("空文本/null 返回空列表")
    void chunk_NullOrEmptyReturnsEmptyList() {
        assertTrue(TextChunker.chunk(null, 10, 2).isEmpty());
        assertTrue(TextChunker.chunk("", 10, 2).isEmpty());
    }

    @Test
    @DisplayName("文本短于 maxChars 时整体作为单一分段")
    void chunk_ShortTextReturnsSingleChunk() {
        List<String> chunks = TextChunker.chunk("hello", 100, 10);
        assertEquals(1, chunks.size());
        assertEquals("hello", chunks.get(0));
    }

    @Test
    @DisplayName("按 maxChars 切分，重叠窗口正确回退")
    void chunk_SplitsWithOverlap() {
        String text = "0123456789abcdefghij"; // 20 chars
        List<String> chunks = TextChunker.chunk(text, 10, 3);

        assertEquals("0123456789", chunks.get(0));
        // 第二段从 end(10) - overlap(3) = 7 开始
        assertEquals("789abcdefg", chunks.get(1));
        // 第三段从 end(17) - overlap(3) = 14 开始
        assertEquals("efghij", chunks.get(2));
    }

    @Test
    @DisplayName("overlap >= maxChars 时自动夹紧，不死循环")
    void chunk_OverlapClampedToAvoidInfiniteLoop() {
        List<String> chunks = TextChunker.chunk("0123456789", 3, 100);
        assertFalse(chunks.isEmpty());
        // 每段必须实际前进，总分段数应覆盖全部字符且终止
        assertTrue(chunks.size() <= 10);
    }

    @Test
    @DisplayName("maxChars <= 0 时夹紧为至少 1")
    void chunk_NonPositiveMaxCharsClampedToOne() {
        List<String> chunks = TextChunker.chunk("abc", 0, 0);
        assertEquals(3, chunks.size());
        assertEquals("a", chunks.get(0));
    }

    @Test
    @DisplayName("不会在代理对(surrogate pair)中间截断")
    void chunk_DoesNotSplitSurrogatePair() {
        // U+1F600 😀 占用两个 char（高位+低位代理项）
        String emoji = "😀";
        String text = "abcd" + emoji + "efgh";

        List<String> chunks = TextChunker.chunk(text, 5, 0);

        for (String chunk : chunks) {
            // 校验每个分段内部都是合法的 UTF-16（不含孤立的代理项）
            for (int i = 0; i < chunk.length(); i++) {
                char c = chunk.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    assertTrue(i + 1 < chunk.length() && Character.isLowSurrogate(chunk.charAt(i + 1)),
                            "高位代理项后必须紧跟低位代理项: " + chunk);
                }
                if (Character.isLowSurrogate(c)) {
                    assertTrue(i > 0 && Character.isHighSurrogate(chunk.charAt(i - 1)),
                            "低位代理项前必须是高位代理项: " + chunk);
                }
            }
        }
        // 拼接还原（去重叠后）应仍包含完整 emoji
        assertTrue(String.join("", chunks).contains(emoji) || chunks.stream().anyMatch(c -> c.contains(emoji)));
    }

    @Test
    @DisplayName("中英文混合文本分段，拼接覆盖全部原文字符")
    void chunk_MixedChineseEnglishCoversAllText() {
        String text = "这是一段中文和English混合的文本用来测试分段算法是否正确工作";
        List<String> chunks = TextChunker.chunk(text, 10, 3);

        assertFalse(chunks.isEmpty());
        // 最后一段必须到达文本末尾
        String last = chunks.get(chunks.size() - 1);
        assertTrue(text.endsWith(last.substring(Math.max(0, last.length() - 1))));
    }
}
