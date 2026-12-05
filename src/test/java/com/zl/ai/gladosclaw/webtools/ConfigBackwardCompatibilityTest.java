package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.ToolsConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigBackwardCompatibilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Test
    void legacyApiKeyImpliesBrave() throws Exception {
        ToolsConfig config = MAPPER.readValue("""
                {"web":{"search":{"apiKey":"brave-key","maxResults":5}}}
                """, ToolsConfig.class);

        assertEquals("brave", config.effectiveSearchProvider());
        assertEquals("builtin", config.effectiveFetchProvider());
        assertEquals("brave-key", config.getBraveApi());
    }

    @Test
    void missingApiKeyMeansNone() throws Exception {
        ToolsConfig config = MAPPER.readValue("""
                {"web":{"search":{}}}
                """, ToolsConfig.class);

        assertEquals("none", config.effectiveSearchProvider());
        assertEquals("builtin", config.effectiveFetchProvider());
    }

    @Test
    void explicitProvidersWin() throws Exception {
        ToolsConfig config = MAPPER.readValue("""
                {"web":{
                  "search":{"provider":"deepseek","apiKey":"old-key"},
                  "fetch":{"provider":"deepseek"}
                }}
                """, ToolsConfig.class);

        assertEquals("deepseek", config.effectiveSearchProvider());
        assertEquals("deepseek", config.effectiveFetchProvider());
    }

    @Test
    void missingWebUsesSafeDefaults() throws Exception {
        ToolsConfig config = MAPPER.readValue("{}", ToolsConfig.class);
        assertEquals("none", config.effectiveSearchProvider());
        assertEquals("builtin", config.effectiveFetchProvider());
        assertEquals("", config.getBraveApi());
    }

    @Test
    void newConfigFieldsHaveNonNullDefaults() {
        ToolsConfig config = new ToolsConfig();
        assertTrue(config.getWeb().getFetch().isAllowOnlyPublicUrls());
        assertEquals(50000, config.getWeb().getFetch().getMaxChars());
        assertFalse(config.getWeb().getAllowPrivateNetwork().isEnabled());
        assertTrue(config.getWeb().getAllowPrivateNetwork().getHosts().isEmpty());
        assertTrue(config.getWeb().getAllowPrivateNetwork().getCidrs().isEmpty());
        assertTrue(config.getWeb().getAllowPrivateNetwork().isAllowResponseToExternalModel());
    }

    @Test
    void serializationDoesNotExposeEffectiveHelpers() throws Exception {
        ToolsConfig config = new ToolsConfig();
        String json = MAPPER.writeValueAsString(config);
        assertFalse(json.contains("effectiveSearchProvider"));
        assertFalse(json.contains("effectiveFetchProvider"));
        assertTrue(json.contains("allowPrivateNetwork"));
    }
}
