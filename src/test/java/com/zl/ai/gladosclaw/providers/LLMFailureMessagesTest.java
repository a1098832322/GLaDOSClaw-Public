package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.Test;

import java.net.NoRouteToHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LLMFailureMessagesTest {

    @Test
    void translatesNetworkFailuresToReadableReason() {
        assertEquals("无法连接到提供商，请检查 API 地址和网络",
                LLMFailureMessages.friendlyMessage("LLM_NETWORK"));
        assertEquals("无法连接到提供商，请检查 API 地址和网络",
                LLMFailureMessages.friendlyMessage("LLM_DNS"));
        assertEquals("请求超时，请检查网络或上游服务状态",
                LLMFailureMessages.friendlyMessage("LLM_TIMEOUT"));
        assertEquals("提供商鉴权失败，请检查 API 密钥",
                LLMFailureMessages.friendlyMessage("LLM_HTTP_401"));
        assertEquals("提供商服务异常，请稍后重试",
                LLMFailureMessages.friendlyMessage("LLM_HTTP_503"));
    }

    @Test
    void returnsNullForUnknownErrorCodeSoCallerCanFallBack() {
        assertNull(LLMFailureMessages.friendlyMessage((String) null));
        assertNull(LLMFailureMessages.friendlyMessage(""));
        assertNull(LLMFailureMessages.friendlyMessage("SOMETHING_ELSE"));
        assertNull(LLMFailureMessages.friendlyMessage("LLM_HTTP_302"));
    }

    @Test
    void findsErrorCodeThroughWrappedCauses() {
        LLMException network = new LLMException(
                "LLM request failed: NoRouteToHostException", new NoRouteToHostException("No route to host"),
                "LLM_NETWORK");
        RuntimeException wrapped = new RuntimeException("agent loop failed", network);

        assertEquals("无法连接到提供商，请检查 API 地址和网络",
                LLMFailureMessages.friendlyMessage((Throwable) wrapped));
        assertTrue(LLMFailureMessages.hasErrorCode(wrapped, "LLM_NETWORK"));
        assertFalse(LLMFailureMessages.hasErrorCode(wrapped, "LLM_TIMEOUT"));
    }

    @Test
    void unknownErrorCodeInChainYieldsNoFriendlyMessage() {
        LLMException opaque = new LLMException("boom", "SOMETHING_ELSE");
        assertNull(LLMFailureMessages.friendlyMessage((Throwable) opaque));
    }

    @Test
    void fallbackDiagnosticKeepsCauseNameAndTruncatesLongMessage() {
        String diagnostic = LLMFailureMessages.fallbackDiagnostic(
                new NoRouteToHostException("No route to host"), 300);
        assertEquals("AI 流式处理失败（NoRouteToHostException）：No route to host", diagnostic);

        String longMessage = "x".repeat(500);
        String truncated = LLMFailureMessages.fallbackDiagnostic(new IllegalStateException(longMessage), 300);
        assertTrue(truncated.length() < 500);
        assertTrue(truncated.startsWith("AI 流式处理失败（IllegalStateException）："));

        assertEquals("AI 流式处理失败（IllegalStateException），请重试。",
                LLMFailureMessages.fallbackDiagnostic(new IllegalStateException(), 300));
    }

    @Test
    void detectsClientDisconnects() {
        assertTrue(LLMFailureMessages.isClientDisconnectMessage("Broken pipe"));
        assertTrue(LLMFailureMessages.isClientDisconnectMessage("Connection reset by peer"));
        assertTrue(LLMFailureMessages.isClientDisconnectMessage("Stream closed"));
        assertTrue(LLMFailureMessages.isClientDisconnectMessage("Canceled"));
        assertFalse(LLMFailureMessages.isClientDisconnectMessage("No route to host"));
        assertFalse(LLMFailureMessages.isClientDisconnectMessage(null));
    }
}
