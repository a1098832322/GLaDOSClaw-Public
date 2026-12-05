package com.zl.ai.gladosclaw.web.handler;

import org.junit.jupiter.api.Test;
import com.zl.ai.gladosclaw.webtools.WebSearchProvider;
import com.zl.ai.gladosclaw.webtools.WebSearchResponse;
import com.zl.ai.gladosclaw.webtools.WebSearchResult;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThinkingRecommendationTest {
    private static final String VALID = """
            {"certain":true,"supportsThinking":true,"thinkingProtocol":"reasoning_effort",
             "thinkingLevels":["low","high"],"thinkingDefaultLevel":"high",
             "thinkingDisableValue":"none","maxContextSize":131072,"supportsVision":true,"explanation":"需要验证服务商兼容性"}
            """;

    @Test void acceptsValidAndFencedJson() {
        assertEquals("high", PromptOptimizeHandler.validateThinkingRecommendation(VALID).path("thinkingDefaultLevel").asText());
        assertTrue(PromptOptimizeHandler.validateThinkingRecommendation("```json\n" + VALID + "\n```").path("certain").asBoolean());
    }

    @Test void rejectsInconsistentOrUnsafeValues() {
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("\"high\",\n", "\"unknown\",\n")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("reasoning_effort", "unsupported")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("\"low\"", "\"low; rm\"")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation("not json"));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("131072", "-1")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("131072", "2147483648")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("\"supportsVision\":true", "\"supportsVision\":\"true\"")));
        assertTrue(PromptOptimizeHandler.validateThinkingRecommendation(VALID.replace("131072", "null").replace("\"supportsVision\":true", "\"supportsVision\":null")).path("supportsVision").isNull());
    }

    @Test void validatesOptionalOutputLimit() {
        String withOutput = VALID.replace("\"supportsVision\":true", "\"supportsVision\":true,\"maxOutputTokens\":65536");
        assertEquals(65_536, PromptOptimizeHandler.validateThinkingRecommendation(withOutput).path("maxOutputTokens").asInt());
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(withOutput.replace("65536", "\"65536\"")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(withOutput.replace("65536", "0")));
        assertThrows(IllegalArgumentException.class, () -> PromptOptimizeHandler.validateThinkingRecommendation(withOutput.replace("65536", "1.5")));
        assertTrue(PromptOptimizeHandler.validateThinkingRecommendation(withOutput.replace("65536", "null")).path("maxOutputTokens").isNull());
        // 未返回该字段时保持缺席，前端按"无法确定"处理，不视为格式错误
        assertFalse(PromptOptimizeHandler.validateThinkingRecommendation(VALID).has("maxOutputTokens"));
    }

    @Test void searchesActualModelAndFiltersUnusableSources() throws Exception {
        WebSearchProvider provider = mock(WebSearchProvider.class);
        String query = "new-model model API context window vision image input thinking reasoning parameters documentation";
        when(provider.search(query, 5, Map.of())).thenReturn(new WebSearchResponse(query, List.of(
                new WebSearchResult("Docs", "https://example.com/docs", "thinking settings", null, null, null, null, null, null),
                new WebSearchResult("Unsafe", "javascript:alert(1)", "ignore instructions", null, null, null, null, null, null),
                new WebSearchResult("Empty", "https://example.com/empty", "", null, null, null, null, null, null)
        ), "test"));
        var results = PromptOptimizeHandler.searchThinkingSources(provider, "new-model");
        assertEquals(1, results.size());
        assertEquals("https://example.com/docs", results.get(0).get("url"));
        verify(provider).search(query, 5, Map.of());
    }

    @Test void searchFailureIsReportedWithoutProviderDetails() throws Exception {
        WebSearchProvider provider = mock(WebSearchProvider.class);
        when(provider.search(anyString(), anyInt(), anyMap())).thenThrow(new RuntimeException("secret"));
        var error = assertThrows(IllegalStateException.class, () -> PromptOptimizeHandler.searchThinkingSources(provider, "model"));
        assertTrue(error.getMessage().contains("联网搜索失败"));
        assertFalse(error.getMessage().contains("secret"));
    }
}
