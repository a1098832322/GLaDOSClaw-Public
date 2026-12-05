package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ExecTool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.tools.WorkspaceDeletionTracker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceDeletionActivityTest {
    @TempDir Path workspace;

    @Test void toolResultReachesLiveEventAndPersistedExecutionRecord() throws Exception {
        var registry = new ToolRegistry();
        registry.register(new ExecTool(workspace.toString()) {
            @Override public String execute(Map<String, Object> args) { return "Error: exit 1"; }
            @Override public WorkspaceDeletionTracker.Result drainWorkspaceDeletions() {
                return new WorkspaceDeletionTracker.Result(List.of("old.txt"), false);
            }
        });
        AtomicInteger calls = new AtomicInteger();
        LLMProvider provider = new LLMProvider() {
            private LLMResponse next() {
                if (calls.getAndIncrement() == 0) {
                    var response = new LLMResponse("");
                    response.setToolCalls(List.of(new ToolCall("exec-1", "exec", Map.of("command", "remove"))));
                    return response;
                }
                return new LLMResponse("done");
            }
            @Override public LLMResponse chat(List<Message> m, List<ToolDefinition> t, String model, Map<String, Object> o) { return next(); }
            @Override public LLMResponse chatStream(List<Message> m, List<ToolDefinition> t, String model, Map<String, Object> o, StreamCallback cb) { return next(); }
            @Override public String getDefaultModel() { return "test"; }
            @Override public String getName() { return "test"; }
        };
        try (var sessions = new SessionManager(workspace.resolve("sessions").toString())) {
            var executor = new ReActExecutor(provider, registry, sessions, "test", "test", 3, 16384);
            executor.setExecutionWorkspace(workspace.toString());
            List<StreamEvent> events = new ArrayList<>();
            executor.executeStream(new ArrayList<>(List.of(Message.user("remove"))), "web:delete",
                    (LLMProvider.EnhancedStreamCallback) events::add, null);
            StreamEvent end = events.stream().filter(e -> e.getType() == StreamEvent.EventType.TOOL_END).findFirst().orElseThrow();
            assertTrue(end.toJson().contains("old.txt"));
            var record = sessions.getExecutionEvents("web:delete").stream()
                    .filter(e -> "end".equals(e.getPhase())).findFirst().orElseThrow();
            assertEquals(List.of("old.txt"), record.getWorkspaceDeletions().deletedPaths());
            assertEquals("FAILED", record.getStatus());
        }
    }
}
