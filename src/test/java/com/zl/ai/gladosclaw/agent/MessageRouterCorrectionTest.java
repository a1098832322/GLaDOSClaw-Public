package com.zl.ai.gladosclaw.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessageRouterCorrectionTest {

    @Test
    void detectsDirectCorrectionsOfTheAssistantResponse() {
        assertTrue(MessageRouter.isUserCorrection("你刚才的回答不对，应该使用 POST 请求。"));
        assertTrue(MessageRouter.isUserCorrection("Your answer is incorrect; use the configured provider."));
    }

    @Test
    void ignoresGenericNegativeWordsAndCommands() {
        assertFalse(MessageRouter.isUserCorrection("请 stop 当前操作。"));
        assertFalse(MessageRouter.isUserCorrection("这个方案不对，我们换一个方向。"));
        assertFalse(MessageRouter.isUserCorrection("请再试一次连接。"));
    }
}
