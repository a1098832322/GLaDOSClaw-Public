package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.*;
import com.zl.ai.gladosclaw.providers.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelsConfigChatProtocolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @Test void oldConfigsDefaultToChatAndKeepUnknownFields() throws Exception {
        var model = mapper.readValue("{\"provider\":\"p\",\"model\":\"m\",\"legacy_extension\":{\"keep\":42}}", ModelsConfig.ModelDefinition.class);
        assertEquals(LLMProtocol.CHAT_COMPLETIONS, model.getChatProtocol());
        assertTrue(model.getUnsupportedParams().isEmpty());
        JsonNode saved = mapper.readTree(mapper.writeValueAsString(model));
        assertEquals(42, saved.path("legacy_extension").path("keep").asInt());
        assertFalse(saved.has("extraFields"));
    }
    @Test void explicitProtocolsAndParameterListsRoundTrip() throws Exception {
        var model = mapper.readValue("{\"chat_protocol\":\"RESPONSES\",\"unsupported_params\":[\"temperature\"]}", ModelsConfig.ModelDefinition.class);
        assertEquals(LLMProtocol.RESPONSES, model.getChatProtocol());
        assertEquals(List.of("temperature"), model.getUnsupportedParams());
        var saved = mapper.readValue(mapper.writeValueAsString(model), ModelsConfig.ModelDefinition.class);
        assertEquals(LLMProtocol.RESPONSES, saved.getChatProtocol());
        assertEquals(List.of("temperature"), saved.getUnsupportedParams());
    }
    @Test void autoAndUnknownProtocolsAreRejected() {
        for (String protocol : List.of("AUTO", "unknown")) assertThrows(Exception.class,
                () -> mapper.readValue("{\"chat_protocol\":\"" + protocol + "\"}", ModelsConfig.ModelDefinition.class));
    }
    @Test void forbiddenFilterNamesCannotRemoveRoutingOrTools() {
        for (String field : List.of("model", "messages", "input", "tools", "store", "stream", "instructions")) {
            assertFalse(RequestParameterFilter.isSupported(field), field);
        }
    }
}
