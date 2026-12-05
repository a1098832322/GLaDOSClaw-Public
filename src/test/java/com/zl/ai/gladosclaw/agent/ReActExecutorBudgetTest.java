package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ReActExecutorBudgetTest {
    @TempDir Path workspace;

    @Test
    void stopsBeforeAnotherRoundWhenSharedBudgetRejectsUsage() throws Exception {
        LLMProvider provider = new LLMProvider() {
            @Override public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                              String model, Map<String, Object> options) {
                LLMResponse response = new LLMResponse("answer");
                response.setUsage(new LLMResponse.UsageInfo(30, 30, 60));
                return response;
            }
            @Override public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                                    String model, Map<String, Object> options,
                                                    StreamCallback callback) {
                return chat(messages, tools, model, options);
            }
            @Override public String getDefaultModel() { return "model"; }
            @Override public String getName() { return "fixture"; }
        };
        ReActExecutor executor = new ReActExecutor(provider, new ToolRegistry(),
                new SessionManager(workspace.resolve("sessions").toString()), "model", "fixture", 3, 128);
        AtomicLong consumed = new AtomicLong();
        executor.setTokenBudgetController(tokens -> consumed.addAndGet(tokens) <= 50);

        String result = executor.execute(List.of(Message.user("work")), "budget-test");

        assertTrue(executor.isTokenBudgetExceeded());
        assertTrue(consumed.get() >= 60);
        assertTrue(result.contains("Token 预算"));
    }
}
