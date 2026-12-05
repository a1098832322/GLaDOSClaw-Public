package com.zl.ai.gladosclaw.knowledge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("DocumentTitles 测试")
class DocumentTitlesTest {

    @Test
    @DisplayName("resolve: 超长标题截断到 60 字符并追加省略号")
    void resolve_TruncatesLongTitle() {
        String title = "A".repeat(80);

        String resolved = DocumentTitles.resolve(title, "正文");

        assertEquals("A".repeat(DocumentTitles.MAX_TITLE_CHARS) + "…", resolved);
        assertEquals(DocumentTitles.MAX_TITLE_CHARS + 1, resolved.length());
    }

    @Test
    @DisplayName("resolve: 空标题回退到正文第一个非空行（上限 40 字符）")
    void resolve_FallsBackToFirstNonBlankLine() {
        assertEquals("正文首行", DocumentTitles.resolve("   ", "\n\n正文首行\n第二行"));

        String longLine = "B".repeat(50);
        String resolved = DocumentTitles.resolve(null, longLine);
        assertEquals("B".repeat(DocumentTitles.MAX_FALLBACK_TITLE_CHARS) + "…", resolved);
    }

    @Test
    @DisplayName("resolve: 标题与正文都不可用时返回未命名文档")
    void resolve_ReturnsUntitledWhenNothingUsable() {
        assertEquals(DocumentTitles.UNTITLED, DocumentTitles.resolve(null, null));
        assertEquals(DocumentTitles.UNTITLED, DocumentTitles.resolve("", "\n \r\n"));
        assertEquals(DocumentTitles.UNTITLED, DocumentTitles.resolve("###", "- > #"));
    }

    @Test
    @DisplayName("sanitizeForPrompt: 换行/控制字符折叠为单行，Markdown 前缀被剥离")
    void sanitize_StripsControlCharsAndMarkdownPrefixes() {
        String sanitized = DocumentTitles.sanitizeForPrompt("## 标题\n第二行\t尾部\u0001\u007F", 60);

        assertEquals("标题 第二行 尾部", sanitized);
        assertEquals("x", DocumentTitles.sanitizeForPrompt("- # x", 60));
        assertEquals("标题", DocumentTitles.sanitizeForPrompt("> ## 标题", 60));
        assertEquals("", DocumentTitles.sanitizeForPrompt(null, 60));
    }
}
