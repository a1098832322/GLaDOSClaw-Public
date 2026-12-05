package com.zl.ai.gladosclaw.channels;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Protected manual layer contract. The workflow supplies credentials before
 * enabling this profile; no credential is ever read by default unit tests.
 */
@EnabledIfSystemProperty(named = "glados.external.channel.enabled", matches = "true")
class ExternalChannelContractTest {
    @Test
    void protectedRunPerformsSendReceiptAndCleanup() {
        ExternalChannelContract.Result result = ExternalChannelContract.run(
                System.getenv("GLADOS_EXTERNAL_CHANNEL_TOKEN"),
                System.getenv("GLADOS_EXTERNAL_CHANNEL_TARGET"),
                System.getenv("GLADOS_EXTERNAL_CHANNEL_SEND_URL"),
                System.getenv("GLADOS_EXTERNAL_CHANNEL_RECEIVE_URL"),
                System.getenv("GLADOS_EXTERNAL_CHANNEL_CLEANUP_URL"));
        assertEquals(ExternalChannelContract.Status.PASSED, result.status(), result.failureCode());
        assertNotBlank(result.requestId());
        assertTrue(result.diagnostic().contains("receipt") && result.diagnostic().contains("cleanup"));
    }

    private static void assertNotBlank(String value) {
        assertTrue(value != null && !value.isBlank(), "external-channel credential/target is required");
    }
}
