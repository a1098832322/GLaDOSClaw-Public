package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Local, network-free gateway contract layer. External channels are never used here. */
class GatewayIntegrationTest {
    @Test
    void rejectsUnsafeIdentifiersAtTheGatewayBoundary() {
        assertTrue(WebUtils.isValidIdentifier("subagent-20260913-1"));
        assertFalse(WebUtils.isValidIdentifier("../other-task"));
        assertFalse(WebUtils.isValidIdentifier("/absolute/path"));
    }
}
