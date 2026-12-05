package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SecuritySelectionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesNestedRequestSelection() throws Exception {
        SecuritySelection selection = SecuritySelection.fromJson(mapper.readTree(
                "{\"securitySelection\":{\"approvalMode\":\"full_auto\",\"fileAccess\":\"host_accessible\"}}"));

        assertEquals(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.FULL_AUTO,
                selection.approvalMode());
        assertEquals(com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE,
                selection.fileAccess());
    }

    @Test
    void missingSelectionPreservesEnvironmentDefaults() throws Exception {
        assertNull(SecuritySelection.fromJson(mapper.readTree("{\"message\":\"hello\"}")));
    }

    @Test
    void allowsPartialSelection() throws Exception {
        SecuritySelection selection = SecuritySelection.fromJson(mapper.readTree(
                "{\"securitySelection\":{\"fileAccess\":\"WORKSPACE_ONLY\"}}"));

        assertNull(selection.approvalMode());
        assertEquals(com.zl.ai.gladosclaw.config.AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY,
                selection.fileAccess());
    }

    @Test
    void rejectsInvalidSelectionValues() {
        assertThrows(IllegalArgumentException.class,
                () -> SecuritySelection.fromJson(mapper.readTree(
                        "{\"securitySelection\":{\"approvalMode\":\"unsafe\"}}")));
    }

    @Test
    void rejectsNonObjectSelection() {
        assertThrows(IllegalArgumentException.class,
                () -> SecuritySelection.fromJson(mapper.readTree(
                        "{\"securitySelection\":\"MANUAL\"}")));
    }

    @Test
    void rejectsSelectionWithoutRecognizedFields() {
        assertThrows(IllegalArgumentException.class,
                () -> SecuritySelection.fromJson(mapper.readTree(
                        "{\"securitySelection\":{\"bogus\":1}}")));
    }
}
