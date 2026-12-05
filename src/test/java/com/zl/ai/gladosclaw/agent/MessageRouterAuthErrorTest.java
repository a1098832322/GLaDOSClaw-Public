package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-TM-R03：个人账号认证失败（触发全局回退）的判定。 */
class MessageRouterAuthErrorTest {

    @Test
    void detectsAuthFailuresAcrossProviders() {
        assertTrue(MessageRouter.isAuthError(new RuntimeException("HTTP 401 Unauthorized")));
        assertTrue(MessageRouter.isAuthError(new RuntimeException("error: 403 forbidden")));
        assertTrue(MessageRouter.isAuthError(new RuntimeException("invalid api key: unauthorized")));
    }

    @Test
    void nonAuthErrorsDoNotTriggerFallback() {
        assertFalse(MessageRouter.isAuthError(new RuntimeException("connection reset")));
        assertFalse(MessageRouter.isAuthError(new RuntimeException("LLM response body exceeds limit")));
        assertFalse(MessageRouter.isAuthError(null));
        assertFalse(MessageRouter.isAuthError(new RuntimeException("")));
    }
}
