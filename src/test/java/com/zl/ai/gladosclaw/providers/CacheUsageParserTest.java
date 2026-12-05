package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CacheUsageParserTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private CacheUsage parse(String json, CacheUsageParser.Format format) throws Exception {
        return CacheUsageParser.parse(mapper.readTree(json), format, 100);
    }

    @Test void responsesAndCompatibleProvidersDistinguishHitMissAndUnknown() throws Exception {
        var hit = parse("{\"input_tokens_details\":{\"cached_tokens\":80}}", CacheUsageParser.Format.RESPONSES);
        assertEquals(CacheUsage.Status.HIT, hit.cacheStatus());
        assertEquals(80, hit.cachedInputTokens());
        assertEquals(java.util.List.of("usage.input_tokens_details.cached_tokens"), hit.rawFieldPaths());
        assertEquals(CacheUsage.Status.MISS, parse("{\"input_tokens_details\":{\"cached_tokens\":0}}", CacheUsageParser.Format.RESPONSES).cacheStatus());
        assertEquals(CacheUsage.Status.HIT, parse("{\"prompt_tokens_details\":{\"cached_tokens\":30}}", CacheUsageParser.Format.CHAT_COMPLETIONS).cacheStatus());
        assertEquals(CacheUsage.Status.MISS, parse("{\"prompt_tokens_details\":{\"cached_tokens\":0}}", CacheUsageParser.Format.CHAT_COMPLETIONS).cacheStatus());
        assertEquals(CacheUsage.Status.UNKNOWN, parse("{}", CacheUsageParser.Format.CHAT_COMPLETIONS).cacheStatus());
    }

    @Test void deepseekAndCreationFieldsRemainDistinct() throws Exception {
        var deep = parse("{\"prompt_cache_hit_tokens\":80,\"prompt_cache_miss_tokens\":20}", CacheUsageParser.Format.CHAT_COMPLETIONS);
        assertEquals(CacheUsage.Status.HIT, deep.cacheStatus());
        assertEquals(80, deep.cachedInputTokens());
        assertEquals(20, deep.uncachedInputTokens());
        assertNull(deep.cacheCreationInputTokens());
        assertEquals(CacheUsage.Status.UNKNOWN, parse("{\"prompt_cache_hit_tokens\":0}", CacheUsageParser.Format.CHAT_COMPLETIONS).cacheStatus());
        assertEquals(CacheUsage.Status.MISS, parse("{\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":100}", CacheUsageParser.Format.CHAT_COMPLETIONS).cacheStatus());
        var dash = parse("{\"prompt_tokens_details\":{\"cached_tokens\":20,\"cache_creation_input_tokens\":30}}", CacheUsageParser.Format.CHAT_COMPLETIONS);
        assertEquals(20, dash.cachedInputTokens());
        assertEquals(30, dash.cacheCreationInputTokens());
        var anthropic = parse("{\"cache_read_input_tokens\":40,\"cache_creation_input_tokens\":30}", CacheUsageParser.Format.ANTHROPIC);
        assertEquals(40, anthropic.cachedInputTokens());
        assertEquals(30, anthropic.cacheCreationInputTokens());
        assertEquals(CacheUsage.Status.UNKNOWN, parse("{\"cache_creation_input_tokens\":30}", CacheUsageParser.Format.ANTHROPIC).cacheStatus());
    }

    @Test void geminiNativeAndSdkEvidenceKeepTheirPathsAndSources() throws Exception {
        var nativeResult = parse("{\"cachedContentTokenCount\":50}", CacheUsageParser.Format.GEMINI);
        assertEquals(CacheUsage.Status.HIT, nativeResult.cacheStatus());
        assertEquals("usageMetadata.cachedContentTokenCount", nativeResult.rawFieldPaths().get(0));
        var sdk = parse("{\"total_cached_tokens\":0}", CacheUsageParser.Format.GEMINI_SDK);
        assertEquals(CacheUsage.Status.MISS, sdk.cacheStatus());
        assertEquals(CacheUsage.SourceType.SDK_USAGE, sdk.sourceType());
    }

    @Test void invalidEvidenceIsUnknownAndNeverExposesBadValues() throws Exception {
        for (String json : java.util.List.of("[]", "{\"prompt_tokens_details\":{\"cached_tokens\":-1}}",
                "{\"prompt_tokens_details\":{\"cached_tokens\":\"5\"}}", "{\"prompt_tokens_details\":{\"cached_tokens\":1.5}}",
                "{\"prompt_tokens_details\":{\"cached_tokens\":101}}", "{\"prompt_tokens\":-1,\"prompt_cache_hit_tokens\":1}", "{\"prompt_cache_hit_tokens\":80,\"prompt_cache_miss_tokens\":30}",
                "{\"prompt_tokens_details\":{\"cached_tokens\":5},\"prompt_cache_hit_tokens\":6}")) {
            CacheUsage result = parse(json, CacheUsageParser.Format.CHAT_COMPLETIONS);
            assertTrue(result.usageParseError(), json);
            assertEquals(CacheUsage.Status.UNKNOWN, result.cacheStatus(), json);
            assertNull(result.cachedInputTokens(), json);
        }
    }

    @Test void chatStreamAndNonStreamUseTheSameEvidence() throws Exception {
        var parser = new StreamResponseParser(mapper);
        String usage = "{\"prompt_tokens\":100,\"completion_tokens\":2,\"total_tokens\":102,\"prompt_cache_hit_tokens\":80,\"prompt_cache_miss_tokens\":20}";
        var nonStream = parser.parseResponse("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}],\"usage\":" + usage + "}");
        var input = new okio.Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: {\"choices\":[],\"usage\":" + usage + "}\n\ndata: [DONE]\n\n");
        var stream = parser.parseStreamResponse(input, null);
        assertEquals(nonStream.getUsage().getCacheUsage(), stream.getUsage().getCacheUsage());
    }

    @Test void responsesStreamAndNonStreamUseTheSameEvidence() throws Exception {
        String response = "{\"id\":\"resp\",\"status\":\"completed\",\"usage\":{\"input_tokens\":100,\"output_tokens\":2,\"input_tokens_details\":{\"cached_tokens\":80}},\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}";
        var nonStream = new ResponsesResponseParser(mapper).parse(response);
        var input = new okio.Buffer().writeUtf8("event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":" + response + "}\n\n");
        var stream = new ResponsesStreamParser(mapper).parse(input, null);
        assertEquals(nonStream.getUsage().getCacheUsage(), stream.getUsage().getCacheUsage());
    }
}
