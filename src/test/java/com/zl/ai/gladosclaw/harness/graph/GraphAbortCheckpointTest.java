package com.zl.ai.gladosclaw.harness.graph;

import com.zl.ai.gladosclaw.collaboration.AgentRole;
import com.zl.ai.gladosclaw.collaboration.SharedContext;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowDefinition;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowNode;
import com.zl.ai.gladosclaw.harness.HarnessComponents;
import com.zl.ai.gladosclaw.harness.HarnessConfig;
import com.zl.ai.gladosclaw.harness.HarnessContext;
import com.zl.ai.gladosclaw.harness.HarnessResult;
import com.zl.ai.gladosclaw.harness.HarnessStatus;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图执行的中止检查点（ARCH-P3-01）。
 *
 * <p>核心回归：中止路径必须落"最后一致状态"检查点，且保存失败必须显式暴露
 * （checkpointSaved=false + 明确错误信息），不能给出可恢复的假象。</p>
 */
class GraphAbortCheckpointTest {

    @TempDir
    Path workspace;

    private static final class BlockingProvider implements LLMProvider {
        private final CountDownLatch gate;

        BlockingProvider(CountDownLatch gate) {
            this.gate = gate;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            try {
                gate.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new LLMResponse("late result");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools,
                                      String model, Map<String, Object> options,
                                      StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override public String getDefaultModel() { return "fixture-model"; }
        @Override public String getName() { return "blocking"; }
    }

    private WorkflowDefinition singleNodeWorkflow() {
        return new WorkflowDefinition("abort-test")
                .addNode(WorkflowNode.single("n1", AgentRole.of("worker", "完成一项工作")));
    }

    private HarnessConfig configWith(WorkflowDefinition workflow) {
        HarnessConfig config = new HarnessConfig();
        config.getParameters().put("workflow", workflow);
        config.getParameters().put("checkpointEnabled", Boolean.TRUE);
        return config;
    }

    // ---------- CheckpointStore 契约 ----------

    @Test
    void saveReturnsTrueOnSuccess() {
        CheckpointStore store = new CheckpointStore(workspace.toString());
        SharedContext shared = new SharedContext("topic", "goal");

        assertTrue(store.save("exec-ok", shared));
        assertTrue(Files.exists(workspace.resolve("harness-checkpoints").resolve("exec-ok.json")));
    }

    @Test
    void saveReturnsFalseWhenUnwritableSoCallersCanDetectFailure() throws Exception {
        // 用一个"父路径是文件"的目录让落盘必然失败
        Path blocker = workspace.resolve("blocker");
        Files.writeString(blocker, "not a directory");
        CheckpointStore store = new CheckpointStore(blocker.toString());

        assertFalse(store.save("exec-fail", new SharedContext("t", "g")),
                "保存失败必须返回 false，而不是静默吞掉");
    }

    @Test
    void restoreReportsMissingCheckpoint() {
        CheckpointStore store = new CheckpointStore(workspace.toString());

        assertFalse(store.restore("does-not-exist", new SharedContext("t", "g")));
    }

    // ---------- 中止路径落检查点 ----------

    @Test
    void abortSavesCheckpointAndReportsAborted() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        HarnessComponents components = new HarnessComponents(
                new BlockingProvider(gate), new ToolRegistry(), null, "test-model",
                workspace.toString(), 1, 128, null, null, null, null);
        GraphBasedHarness harness = new GraphBasedHarness(components, configWith(singleNodeWorkflow()));

        AtomicReference<HarnessResult> resultRef = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                resultRef.set(harness.execute(new HarnessContext("session-graph")));
            } catch (Exception e) {
                // 中止语义由结果断言覆盖
            }
        });
        runner.start();

        long deadline = System.currentTimeMillis() + 10_000;
        while (harness.getStatus() != HarnessStatus.RUNNING && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(HarnessStatus.RUNNING, harness.getStatus(), "应进入 RUNNING");

        harness.abort();
        gate.countDown();
        runner.join(15_000);
        assertFalse(runner.isAlive(), "执行线程应已结束");

        HarnessResult result = resultRef.get();
        assertNotNull(result);
        assertEquals(HarnessStatus.ABORTED, result.getStatus());
        assertEquals(Boolean.TRUE, result.getMetadata().get("checkpointSaved"),
                "中止时应成功落检查点");
    }
}
