package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §6.5：provider 层日志脱敏。日志只保留 provider、model、请求关联 ID、
 * 工具数量/名称摘要与 SSE 错误类别；不记录密钥、完整 Authorization 头或含敏感数据的请求体。
 */
class ProviderLogSanitizerTest {

    private static ToolDefinition tool(String name) {
        return new ToolDefinition(name, "描述文本不应出现在摘要里", Map.of("type", "object"));
    }

    @Test
    void errorCategoryClassifiesCommonUpstreamFailures() {
        assertEquals(ProviderLogSanitizer.CATEGORY_CONTEXT_LENGTH,
                ProviderLogSanitizer.errorCategory("context_length_exceeded: too many tokens"));
        assertEquals(ProviderLogSanitizer.CATEGORY_RATE_LIMIT,
                ProviderLogSanitizer.errorCategory("Rate limit reached for gpt-5.6-luna"));
        assertEquals(ProviderLogSanitizer.CATEGORY_AUTH,
                ProviderLogSanitizer.errorCategory("Invalid API key provided"));
        assertEquals(ProviderLogSanitizer.CATEGORY_INVALID_REQUEST,
                ProviderLogSanitizer.errorCategory("invalid_request_error: missing model"));
        assertEquals(ProviderLogSanitizer.CATEGORY_NONE, ProviderLogSanitizer.errorCategory(null));
        assertEquals(ProviderLogSanitizer.CATEGORY_NONE, ProviderLogSanitizer.errorCategory("   "));
    }

    @Test
    void unclassifiableUpstreamErrorsAreStillReportedAsUpstream() {
        // 本次日志里的真实错误串：归不了类，但必须说明"这是上游的错误"而不是丢掉
        assertEquals(ProviderLogSanitizer.CATEGORY_UPSTREAM, ProviderLogSanitizer.errorCategory(
                "basispoints raw transport requires a declared custom tool"));
        assertEquals(ProviderLogSanitizer.CATEGORY_UPSTREAM, ProviderLogSanitizer.errorCategory(
                "basispoints returned a tool outside the client's catalog"));
    }

    @Test
    void safeExcerptRedactsProviderKeysAndAuthorizationHeaders() {
        String excerpt = ProviderLogSanitizer.safeExcerpt(
                "request rejected: Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz012345");

        assertFalse(excerpt.contains("sk-abcdefghijklmnopqrstuvwxyz012345"), excerpt);
        assertFalse(excerpt.contains("abcdefghijklmnopqrstuvwxyz012345"), excerpt);
        assertTrue(excerpt.contains("request rejected"), "诊断上下文应保留：" + excerpt);
    }

    @Test
    void safeExcerptReplacesTextThatStillLooksSensitive() {
        // 脱敏后仍像凭据的文本整体替换：宁可少一条细节，也不让凭据落盘
        String excerpt = ProviderLogSanitizer.safeExcerpt("failed to use secret material");

        assertEquals(ProviderLogSanitizer.UNPRINTABLE, excerpt);
    }

    @Test
    void safeExcerptBoundsLengthAndHandlesNull() {
        String longText = "x".repeat(500);
        String excerpt = ProviderLogSanitizer.safeExcerpt(longText, 50);

        assertEquals(51, excerpt.length(), "50 字符 + 省略号");
        assertTrue(excerpt.endsWith("…"));
        assertEquals("", ProviderLogSanitizer.safeExcerpt(null));
        assertEquals("", ProviderLogSanitizer.safeExcerpt(null, 10));
    }

    @Test
    void errorSummaryHidesUnixWindowsAndUncPathsWithoutRemovingEndpointUrls() {
        String raw = "gateway failed sk-abcdefgh12345678 at /Users/alice/private.txt, "
                + "C:\\Users\\alice\\private.txt and \\\\server\\share\\private.txt; "
                + "endpoint https://api.example.com/v1/responses";
        String summary = ProviderLogSanitizer.safeErrorSummary(raw);
        assertTrue(summary.contains("gateway failed"));
        assertTrue(summary.contains("<redacted:path>"));
        assertFalse(summary.contains("sk-abcdefgh12345678"));
        assertFalse(summary.contains("/Users/alice"));
        assertFalse(summary.contains("C:\\Users"));
        assertFalse(summary.contains("\\\\server"));
        assertTrue(summary.contains("https://api.example.com/v1/responses"));
    }

    @Test
    void errorSummaryBoundsTotalLengthIncludingEllipsis() {
        assertEquals("", ProviderLogSanitizer.safeErrorSummary(null));
        assertEquals("", ProviderLogSanitizer.safeErrorSummary(""));
        assertEquals("gateway failed", ProviderLogSanitizer.safeErrorSummary("gateway failed"));
        for (int length : new int[]{199, 200, 201, 500}) {
            String summary = ProviderLogSanitizer.safeErrorSummary("x".repeat(length));
            assertTrue(summary.length() <= 200);
        }
        assertEquals(200, ProviderLogSanitizer.safeErrorSummary("x".repeat(500)).length());
        assertEquals(ProviderLogSanitizer.UNPRINTABLE,
                ProviderLogSanitizer.safeErrorSummary("failed to use secret material"));
    }

    @Test
    void toolCatalogDigestListsNamesNotDescriptions() {
        String digest = ProviderLogSanitizer.toolCatalogDigest(
                List.of(tool("exec"), tool("ask_user"), tool("view_image")));

        assertEquals("3:[ask_user, exec, view_image]", digest);
        assertFalse(digest.contains("描述文本"), "摘要只含名字，不含描述与参数 schema");
    }

    @Test
    void toolCatalogDigestBoundsAndDeduplicates() {
        assertEquals("0", ProviderLogSanitizer.toolCatalogDigest(null));
        assertEquals("0", ProviderLogSanitizer.toolCatalogDigest(List.of()));
        // 前缀数字是声明的定义条数（与 tools_count 同口径），名字列表去重
        assertEquals("2:[exec]",
                ProviderLogSanitizer.toolCatalogDigest(List.of(tool("exec"), tool("exec"))));

        List<ToolDefinition> many = java.util.stream.IntStream.range(0, 40)
                .mapToObj(i -> tool(String.format("tool_%02d", i)))
                .toList();
        String digest = ProviderLogSanitizer.toolCatalogDigest(many);
        assertTrue(digest.contains("…(+"), "超出上限的名字应折叠：" + digest);
        assertTrue(digest.length() <= 400);
    }

    @Test
    void correlationIdReusesExecutionRunIdAndFallsBackOtherwise() {
        assertEquals("run-42", ProviderLogSanitizer.correlationId(Map.of("execution_run_id", "run-42")));
        assertEquals("run-42", ProviderLogSanitizer.correlationId(Map.of("execution_run_id", "  run-42  ")));

        String generated = ProviderLogSanitizer.correlationId(Map.of());
        assertNotNull(generated);
        assertTrue(generated.startsWith("llm-"), generated);
        assertNotEquals(generated, ProviderLogSanitizer.correlationId(Map.of()),
                "缺失时每次生成不同 ID，避免不同请求被串成一条");
        assertTrue(ProviderLogSanitizer.correlationId(null).startsWith("llm-"));
    }
}
