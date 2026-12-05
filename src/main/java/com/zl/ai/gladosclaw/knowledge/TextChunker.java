package com.zl.ai.gladosclaw.knowledge;

import java.util.ArrayList;
import java.util.List;

/** 按字符数分段，支持重叠窗口；不在代理对（surrogate pair）中间截断。 */
public final class TextChunker {

    private TextChunker() {
    }

    public static List<String> chunk(String text, int maxChars, int overlap) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        int safeMaxChars = Math.max(1, maxChars);
        int safeOverlap = Math.max(0, Math.min(overlap, safeMaxChars - 1));

        List<String> chunks = new ArrayList<>();
        int length = text.length();
        int start = 0;
        while (start < length) {
            int end = Math.min(start + safeMaxChars, length);
            end = avoidSplittingSurrogatePair(text, end);
            chunks.add(text.substring(start, end));
            if (end >= length) {
                break;
            }
            int nextStart = end - safeOverlap;
            start = nextStart > start ? nextStart : end;
        }
        return chunks;
    }

    /** 若截断点落在高位代理项之后(低位代理项之前)，回退一位，避免拆散一个字符。 */
    private static int avoidSplittingSurrogatePair(String text, int index) {
        if (index > 0 && index < text.length()
                && Character.isHighSurrogate(text.charAt(index - 1))
                && Character.isLowSurrogate(text.charAt(index))) {
            return index - 1;
        }
        return index;
    }
}
