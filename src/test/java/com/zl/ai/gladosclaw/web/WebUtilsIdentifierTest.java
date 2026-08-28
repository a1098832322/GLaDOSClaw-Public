package com.zl.ai.gladosclaw.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebUtilsIdentifierTest {

    @Test
    void acceptsOnlyIdentifiersSafeForFileNames() {
        assertTrue(WebUtils.isValidIdentifier("team-alpha_01"));
        assertTrue(WebUtils.isValidIdentifier("agent-开发"));

        for (String invalid : new String[]{"..", "%2e%2e", "a/b", "a\\b", "C:temp", "\\\\server\\share", "a.b"}) {
            assertFalse(WebUtils.isValidIdentifier(invalid), invalid);
        }
    }
}
