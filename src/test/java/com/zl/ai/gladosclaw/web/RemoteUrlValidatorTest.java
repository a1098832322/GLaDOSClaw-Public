package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RemoteUrlValidatorTest {

    @Test
    void rejectsLoopbackAndInsecureTargets() {
        assertThrows(Exception.class, () -> RemoteUrlValidator.requirePublicHttps("http://8.8.8.8/file.zip"));
        assertThrows(Exception.class, () -> RemoteUrlValidator.requirePublicHttps("https://127.0.0.1/file.zip"));
        assertThrows(Exception.class, () -> RemoteUrlValidator.requirePublicHttps("https://[::1]/file.zip"));
    }

    @Test
    void acceptsPublicHttpsAndRequiresMatchingOrigin() {
        assertDoesNotThrow(() -> RemoteUrlValidator.requirePublicHttps("https://8.8.8.8/file.zip"));
        assertDoesNotThrow(() -> RemoteUrlValidator.requireSameHttpsOrigin(
                "https://8.8.8.8/registry.json", "https://8.8.8.8/download/skill.zip"));
        assertThrows(Exception.class, () -> RemoteUrlValidator.requireSameHttpsOrigin(
                "https://8.8.8.8/registry.json", "https://1.1.1.1/download/skill.zip"));
    }
}
