package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntegrationDescriptorExposeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Test
    void exposeDefaultsToTrueAndFalseIsHonored() throws Exception {
        IntegrationDescriptor descriptor = MAPPER.readValue("""
                {"arguments":[
                  {"name":"a"},
                  {"name":"b","expose":false},
                  {"name":"c","expose":true}
                ]}
                """, IntegrationDescriptor.class);

        assertTrue(descriptor.getArguments().get(0).isExposed());
        assertFalse(descriptor.getArguments().get(1).isExposed());
        assertTrue(descriptor.getArguments().get(2).isExposed());
    }

    @Test
    void exposeIsSerializedAsJacksonPropertyOnlyWhenSet() throws Exception {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        IntegrationDescriptor.ArgumentSpec argument =
                new IntegrationDescriptor.ArgumentSpec();
        argument.setName("a");
        descriptor.getArguments().add(argument);

        String defaultJson = MAPPER.writeValueAsString(descriptor);
        assertFalse(defaultJson.contains("expose"), defaultJson);
        assertFalse(defaultJson.contains("exposed"), defaultJson);

        argument.setExpose(false);
        String explicitJson = MAPPER.writeValueAsString(descriptor);
        assertTrue(explicitJson.contains("\"expose\":false"), explicitJson);
    }
}
