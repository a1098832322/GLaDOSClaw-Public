package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubagentManagerSchedulingTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path workspace;

    @Test
    void keepsQueuedStateAndRejectsWithoutCallerRuns() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1);
        try {
            String first = manager.spawn("first", null, "web", "one", "alice", context);
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            SubagentManager.SubagentTask firstTask = taskFor(manager, first);
            String second = manager.spawn("second", null, "web", "one", "alice", context);
            String rejected = manager.spawn("third", null, "web", "one", "alice", context);

            SubagentManager.SubagentTask secondTask = taskFor(manager, second);
            SubagentManager.SubagentTask rejectedTask = taskFor(manager, rejected);
            assertEquals("QUEUED", secondTask.getState());
            assertEquals(0L, secondTask.getStartedAt());
            assertEquals("REJECTED", rejectedTask.getState());
            assertEquals(SubagentOutcome.REJECTED, rejectedTask.getOutcome());
            assertFalse(provider.calledOn(Thread.currentThread()));

            assertTrue(manager.cancel(secondTask.getId()));
            assertEquals("CANCELLED", secondTask.getState());
            provider.release.countDown();
            waitFor(() -> "SUCCEEDED".equals(firstTask.getState()));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void sameUserSubagentsRunConcurrentlyEvenWhenLegacySharedDispatcherIsSerialized() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        ExecutorService legacyExecutor = Executors.newFixedThreadPool(2);
        FairTaskDispatcher legacyDispatcher = new FairTaskDispatcher(legacyExecutor, 2, true);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), legacyDispatcher);
        try {
            manager.spawn("first", null, "web", "one", "alice", context);
            manager.spawn("second", null, "web", "one", "alice", context);

            waitFor(() -> provider.calls.get() == 2);
            assertEquals(2, provider.calls.get());
        } finally {
            provider.release.countDown();
            manager.shutdown();
            legacyDispatcher.shutdown();
            legacyExecutor.shutdownNow();
        }
    }

    @Test
    void defaultManagerRunsMoreThanTwoIoBoundSubagentsConcurrently() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry());
        try {
            manager.spawn("first", null, "web", "one", "alice", context);
            manager.spawn("second", null, "web", "one", "alice", context);
            manager.spawn("third", null, "web", "one", "alice", context);

            waitFor(() -> provider.calls.get() >= 3);
            assertTrue(provider.calls.get() >= 3,
                    "default subagent scheduling must not stop at the old two-worker core pool");
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void branchCancellationDoesNotCancelSiblingAndLateResultCannotSucceed() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 2, 2, 2);
        try {
            String first = manager.spawn("first", null, "cli", "one", "alice", context);
            String second = manager.spawn("second", null, "cli", "two", "alice", context);
            waitFor(() -> provider.calls.get() == 2);
            SubagentManager.SubagentTask firstTask = taskFor(manager, first);
            SubagentManager.SubagentTask secondTask = taskFor(manager, second);
            assertTrue(manager.cancel(firstTask.getId()));
            provider.release.countDown();
            waitFor(() -> firstTask.getOutcome() != null && secondTask.getOutcome() != null);
            assertEquals("CANCELLED", firstTask.getState());
            assertEquals("SUCCEEDED", secondTask.getState());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void persistsCompletedTaskAndMarksInterruptedTaskForRecovery() throws Exception {
        LLMProvider provider = new FastProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager first = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        String completed = first.spawn("persist me", null, "web", "one", "alice", context);
        waitFor(() -> "SUCCEEDED".equals(taskForUnchecked(first, completed).getState()));
        assertEquals("SUCCEEDED", taskFor(first, completed).getState());
        first.shutdown();

        SubagentManager restored = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        try {
            assertEquals("SUCCEEDED", restored.getTask(taskForId(completed)).getState());
        } finally {
            restored.shutdown();
        }
    }

    @Test
    void exposesLongResultsThroughAnOpaqueProtectedArtifactReference() throws Exception {
        LLMProvider provider = new LargeResultProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        try {
            String raw = manager.spawn("large result", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            waitFor(() -> "SUCCEEDED".equals(task.getState()));
            JsonNode detail = manager.taskNode(task, true);
            String artifactId = detail.path("resultArtifact").path("artifactId").asText();
            assertFalse(artifactId.isBlank());
            assertTrue(detail.path("resultTruncated").asBoolean());
            assertTrue(detail.path("resultArtifact").path("protected").asBoolean());
            assertEquals(20_000, detail.path("resultTotalChars").asInt());
            assertEquals(100, manager.artifactPage(task, artifactId, 19_900, 200)
                    .path("result").asText().length());
            assertEquals(null, manager.artifactPage(task, "artifact-for-another-task", 0, 10));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void aSecondManagerMarksAnInFlightTaskForRecovery() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager first = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 5000, 5000, 0);
        String raw = first.spawn("recover me", null, "web", "one", "alice", context);
        assertTrue(provider.entered.await(2, TimeUnit.SECONDS));

        SubagentManager restored = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 5000, 5000, 0);
        try {
            SubagentManager.SubagentTask task = restored.getTask(taskForId(raw));
            assertEquals("RECOVERY_REQUIRED", task.getState());
            assertEquals("RECOVERY_REQUIRED", task.getFailureCode());
            assertThrows(IllegalArgumentException.class,
                    () -> restored.retry(task.getId(), "alice", "retry-without-confirmation"));
        } finally {
            provider.release.countDown();
            restored.shutdown();
            first.shutdown();
        }
    }

    @Test
    void reportsExecutionTimeoutAsDistinctTerminalState() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 40, 1000, 0);
        try {
            String raw = manager.spawn("timeout", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            waitFor(() -> "TIMED_OUT".equals(task.getState()));
            assertEquals(SubagentOutcome.TIMED_OUT, task.getOutcome());
            assertEquals("SUBAGENT_EXECUTION_TIMEOUT", task.getFailureCode());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void executionTimeoutShowsStoppingUntilTheWorkerActuallyStops() throws Exception {
        NonInterruptibleProvider provider = new NonInterruptibleProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 40, 1000, 0);
        try {
            String raw = manager.spawn("timeout", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            // 超时已触发但执行线程仍在运行：必须显示“超时停止中”（非终态），不能谎报“已超时”。
            waitFor(() -> "TIMING_OUT".equals(task.getState()));
            assertEquals("execution_timeout_stopping", task.getPhase());
            assertFalse(List.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT", "REJECTED", "RECOVERY_REQUIRED")
                    .contains(task.getState()));
            // 执行线程真正停止后才落终态，且终态是超时而不是取消。
            provider.release.countDown();
            waitFor(() -> "TIMED_OUT".equals(task.getState()));
            assertEquals(SubagentOutcome.TIMED_OUT, task.getOutcome());
            assertEquals("SUBAGENT_EXECUTION_TIMEOUT", task.getFailureCode());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void persistsTeamAssociationAndCancelsOnlyThatTeam() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        // 超时预算放宽：本用例验证的是团队取消语义，不能让 1s 执行超时与 cancel 竞争
        // （负载下超时先触发时，终态是 TIMED_OUT 而非 CANCELLED，属正确的超时行为）。
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 2, 2, 2, 60000, 60000, 0);
        try {
            String teamTask = manager.spawnForTeam("team work", "team child", "web", "team-a",
                    "alice", "team-1", "task-1", "plan-1", 3, 4);
            String other = manager.spawn("unrelated", null, "web", "direct", "alice", context);
            waitFor(() -> provider.calls.get() == 2);
            SubagentManager.SubagentTask teamChild = taskFor(manager, teamTask);
            SubagentManager.SubagentTask unrelated = taskFor(manager, other);
            assertEquals("team-1", teamChild.getTeamId());
            assertEquals("task-1", teamChild.getTeamTaskId());
            assertEquals(3, teamChild.getPlanVersion());
            assertEquals(4, teamChild.getGeneration());
            assertEquals(1, manager.teamProjection("team-1").path("subagentCount").asInt());
            assertEquals(1, manager.cancelTeam("team-1"));
            provider.release.countDown();
            waitFor(() -> "CANCELLED".equals(teamChild.getState()));
            waitFor(() -> "SUCCEEDED".equals(unrelated.getState()));
            assertEquals("SUCCEEDED", unrelated.getState());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void autoModeUsesBackgroundOnlyWhenResultIsNotRequired() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        try {
            String raw = manager.spawnAuto("independent", null, "web", "auto", "alice", context, false);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            assertEquals("auto", task.getRequestedMode());
            assertTrue(task.getModeReason().contains("无需当前推理轮次结果"));
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void marksWorkspaceInitializationFailureAsTerminalFailure() throws Exception {
        FastProvider provider = new FastProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        Files.createDirectories(workspace.resolve(".git"));
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        try {
            String raw = manager.spawnForTeam("workspace setup failure", null, "web", "team-a", "alice",
                    "team-1", "task-1", "plan-1", 1, 1);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            waitFor(() -> task.getOutcome() != null);
            assertEquals("FAILED", task.getState());
            assertEquals("SUBAGENT_EXECUTION_FAILED", task.getFailureCode());
            assertTrue(task.getEndedAt() > 0);
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void normalParentTurnCompletionDoesNotCancelBackgroundTask() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        CancellationToken parentToken = new CancellationToken();
        AgentExecutionContext context = context(provider, parentToken, "turn-background");
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 1000, 1000, 0);
        try {
            String raw = manager.spawn("background", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask task = taskFor(manager, raw);
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            // ProviderExecution closes this token after a normal top-level turn.
            parentToken.cancel();
            assertTrue("RUNNING".equals(task.getState()) || "STARTING".equals(task.getState()));
            provider.release.countDown();
            waitFor(() -> "SUCCEEDED".equals(task.getState()));
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void cancellingRootExecutionCancelsQueuedAndRunningChildren() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = context(provider, new CancellationToken(), "turn-cancel");
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 1, 1, 1, 5000, 5000, 0);
        try {
            String first = manager.spawn("first", null, "web", "one", "alice", context);
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            String second = manager.spawn("second", null, "web", "one", "alice", context);
            SubagentManager.SubagentTask firstTask = taskFor(manager, first);
            SubagentManager.SubagentTask secondTask = taskFor(manager, second);
            assertEquals(2, manager.cancelRootExecution("turn-cancel"));
            waitFor(() -> "CANCELLED".equals(firstTask.getState()));
            assertEquals("CANCELLED", secondTask.getState());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    private static AgentExecutionContext context(LLMProvider provider, CancellationToken token, String executionId) {
        return new AgentExecutionContext(provider, "fixture", "model", 1, 128,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, AgentConstants.DEFAULT_TEMPERATURE, 1,
                null, HookDispatcher.noop(), 7, token,
                ToolInvocationPolicy.permissive(), executionId, "", executionId);
    }

    @Test
    void cancellingARunningTaskReleasesItsResourceLeaseAndKeepsSiblingsIntact() throws Exception {
        // N-18：取消必须真正释放资源租约（而不是只改状态），且不牵连兄弟任务。
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 2, 2, 2, 60000, 60000, 0);
        // SERIAL：同队任务共用一把租约，取消后必须释放（REJECT 策略下不会获取租约）。
        manager.setResourceConflictPolicy(com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.SERIAL);
        try {
            String first = manager.spawnForTeam("write shared file", null, "web", "team-a", "alice",
                    "team-1", "task-1", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            assertFalse(manager.heldResourceLeaseKeys().isEmpty(), "运行中应持有资源租约");

            SubagentManager.SubagentTask firstTask = taskFor(manager, first);
            assertTrue(manager.cancel(firstTask.getId()));
            provider.release.countDown();
            waitFor(() -> "CANCELLED".equals(firstTask.getState()));
            waitFor(() -> manager.heldResourceLeaseKeys().isEmpty());
            assertTrue(manager.heldResourceLeaseKeys().isEmpty(), "取消后资源租约必须释放");

            // 释放后同范围的新任务可以重新获得租约（兄弟不被误取消）。
            provider.release.countDown();
            String next = manager.spawnForTeam("write shared file again", null, "web", "team-a", "alice",
                    "team-1", "task-2", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            SubagentManager.SubagentTask nextTask = taskFor(manager, next);
            assertFalse("CANCELLED".equals(nextTask.getState()),
                    () -> "兄弟/后续任务不应被牵连：" + nextTask.getState());
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void rejectsConcurrentTeamResourceLeaseConflict() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 2, 2, 2, 1000, 1000, 0);
        try {
            String first = manager.spawnForTeam("write shared file", null, "web", "team-a", "alice",
                    "team-1", "task-1", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            String rejected = manager.spawnForTeam("also write shared file", null, "web", "team-a", "alice",
                    "team-1", "task-2", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            assertEquals("REJECTED", taskFor(manager, rejected).getState());
            assertEquals("SUBAGENT_QUOTA_EXCEEDED", taskFor(manager, rejected).getFailureCode());
            provider.release.countDown();
            SubagentManager.SubagentTask firstTask = taskFor(manager, first);
            waitFor(() -> "SUCCEEDED".equals(firstTask.getState()));
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    @Test
    void queuesTeamResourceConflictWhenHarnessPolicyAllowsQueueing() throws Exception {
        BlockingProvider provider = new BlockingProvider();
        AgentExecutionContext context = new AgentExecutionContext(provider, "fixture", "model", 1, 128, 7);
        SubagentManager manager = new SubagentManager(() -> context, workspace.toString(), null,
                new ToolRegistry(), 2, 2, 2, 5000, 5000, 0);
        manager.setResourceConflictPolicy(com.zl.ai.gladosclaw.harness.ResourceConflictPolicy.QUEUE);
        try {
            String first = manager.spawnForTeam("write shared file", null, "web", "team-a", "alice",
                    "team-1", "task-1", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
            String second = manager.spawnForTeam("also write shared file", null, "web", "team-a", "alice",
                    "team-1", "task-2", "plan-1", 1, 1, List.of("workspace:/shared.txt"));
            SubagentManager.SubagentTask secondTask = taskFor(manager, second);
            assertEquals("STARTING", secondTask.getState());
            assertEquals(1, provider.calls.get());
            provider.release.countDown();
            waitFor(() -> "SUCCEEDED".equals(taskForUnchecked(manager, first).getState()));
            waitFor(() -> "SUCCEEDED".equals(secondTask.getState()));
        } finally {
            provider.release.countDown();
            manager.shutdown();
        }
    }

    private static SubagentManager.SubagentTask taskFor(SubagentManager manager, String json) throws Exception {
        JsonNode node = JSON.readTree(json);
        return manager.getTask(node.path("taskId").asText());
    }

    private static String taskForId(String json) throws Exception {
        return JSON.readTree(json).path("taskId").asText();
    }

    private static SubagentManager.SubagentTask taskForUnchecked(SubagentManager manager, String json) {
        try { return taskFor(manager, json); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 3000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(10L);
        assertTrue(condition.getAsBoolean(), "timed out waiting for subagent task");
    }

    private static final class BlockingProvider implements LLMProvider {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();
        private volatile Thread lastThread;

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            lastThread = Thread.currentThread();
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("cancelled");
            }
            return new LLMResponse("done");
        }

        boolean calledOn(Thread thread) { return lastThread == thread; }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "fixture"; }
    }

    /** 忽略线程中断的阻塞 provider：模拟不可瞬时打断的模型请求/工具调用。 */
    private static final class NonInterruptibleProvider implements LLMProvider {
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            try {
                while (!release.await(50, TimeUnit.SECONDS)) {
                    // 保持阻塞，直到测试放行；中断被有意忽略。
                }
            } catch (InterruptedException e) {
                // 中断不终止等待：真实场景中阻塞 IO 不响应 interrupt。
            }
            return new LLMResponse("done");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "fixture"; }
    }

    private static final class FastProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            return new LLMResponse("persisted result");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "fixture"; }
    }

    private static final class LargeResultProvider implements LLMProvider {
        private static final String RESULT = String.join("", Collections.nCopies(20_000, "x"));

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model,
                                Map<String, Object> options) {
            return new LLMResponse(RESULT);
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "model"; }
        @Override public String getName() { return "fixture"; }
    }
}
