package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 明文 payload 的白名单与上限校验（设计 §3.2 / §3.4）。
 */
class ShareBundleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ShareBundle parse(String json) {
        return ShareBundle.parse(json, MAPPER);
    }

    @Test
    void acceptsWhitelistedSections() {
        ShareBundle bundle = parse("{\"schema\":1,\"label\":\"x\",\"includesSecrets\":true,"
                + "\"providers\":[{\"name\":\"openai\",\"apiBase\":\"u\",\"apiKey\":\"k\"}],"
                + "\"models\":[{\"id\":\"m\",\"provider\":\"openai\"}],"
                + "\"knowledgeBase\":{\"store\":{\"type\":\"qdrant\",\"url\":\"http://127.0.0.1:6333\"},"
                + "\"embedding\":{\"baseUrl\":\"u\",\"model\":\"m\"}}}");
        assertEquals(1, bundle.providers().size());
        assertEquals(1, bundle.models().size());
        assertEquals("qdrant", bundle.store().get("type").asText());
    }

    @Test
    void unknownTopLevelSectionRejected() {
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"agent\":{\"security\":{}}}"));
        assertEquals(ShareValidation.ERR_UNKNOWN_SECTION, error.code());
    }

    @Test
    void unknownKnowledgeBaseSectionRejected() {
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"knowledgeBase\":{\"chunking\":{}}}"));
        assertEquals(ShareValidation.ERR_UNKNOWN_SECTION, error.code());
    }

    @Test
    void gatewayAndTeamRejected() {
        for (String section : new String[]{"gateway", "team", "tools", "mcpServers", "externalServices"}) {
            ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                    () -> parse("{\"schema\":1,\"" + section + "\":{}}"),
                    section + " 必须被拒绝");
            assertEquals(ShareValidation.ERR_UNKNOWN_SECTION, error.code());
        }
    }

    @Test
    void unsupportedSchemaRejected() {
        assertEquals(ShareValidation.ERR_VERSION_UNSUPPORTED, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":2}")).code());
    }

    @Test
    void invalidProviderNameRejected() {
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"providers\":[{\"name\":\"bad/name\"}]}")).code());
    }

    @Test
    void duplicateModelIdRejected() {
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"models\":["
                        + "{\"id\":\"m\",\"provider\":\"p\"},"
                        + "{\"id\":\"m\",\"provider\":\"p\"}]}")).code());
    }

    @Test
    void unknownVectorStoreTypeRejected() {
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"knowledgeBase\":{\"store\":{\"type\":\"nope\"}}}")).code());
    }

    @Test
    void maskedSecretRejected() {
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"providers\":[{\"name\":\"p\",\"apiKey\":\"sk-****abcd\"}]}")).code());
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"knowledgeBase\":{\"store\":"
                        + "{\"type\":\"qdrant\",\"apiKey\":\"ab****cd\"}}}")).code());
    }

    @Test
    void oversizedFieldRejected() {
        String huge = "x".repeat(ShareValidation.MAX_STRING_LENGTH + 1);
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class,
                () -> parse("{\"schema\":1,\"providers\":[{\"name\":\"p\",\"apiBase\":\"" + huge + "\"}]}")).code());
    }

    @Test
    void tooManyProvidersRejected() {
        StringBuilder sb = new StringBuilder("{\"schema\":1,\"providers\":[");
        for (int i = 0; i <= ShareValidation.MAX_PROVIDERS; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"p").append(i).append("\"}");
        }
        sb.append("]}");
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class, () -> parse(sb.toString())).code());
    }

    @Test
    void labelTruncatedNotRejected() {
        String longLabel = "a".repeat(ShareValidation.MAX_LABEL_CHARS + 50);
        ShareBundle bundle = parse("{\"schema\":1,\"label\":\"" + longLabel + "\"}");
        assertEquals(ShareValidation.MAX_LABEL_CHARS, bundle.label().length());
    }

    @Test
    void nonObjectRootRejected() {
        assertEquals(ShareValidation.ERR_MALFORMED, assertThrows(
                ShareValidation.ShareException.class, () -> parse("[]")).code());
        assertEquals(ShareValidation.ERR_MALFORMED, assertThrows(
                ShareValidation.ShareException.class, () -> parse("not json")).code());
    }
}
