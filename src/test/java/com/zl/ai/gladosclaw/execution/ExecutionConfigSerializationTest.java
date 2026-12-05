package com.zl.ai.gladosclaw.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.AgentConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExecutionConfigSerializationTest {
    @Test void agentConfigAcceptsCaseInsensitiveBackendValuesAndKeepsDefaults() throws Exception {
        AgentConfig config = new ObjectMapper().readValue(
                "{\"execBackend\":\"wsl\",\"wslDistribution\":\"Ubuntu\"}", AgentConfig.class);
        assertEquals(ExecBackend.WSL, config.getExecBackend());
        assertEquals("Ubuntu", config.getWslDistribution());
        assertEquals(WslWorkingDirectoryMode.AUTO, config.getWslWorkingDirectoryMode());
    }
}
