package com.zl.ai.gladosclaw.collaboration.workflow;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import com.zl.ai.gladosclaw.collaboration.CollaborationExecutorPool;
import com.zl.ai.gladosclaw.collaboration.ExecutionContext;
import com.zl.ai.gladosclaw.collaboration.SharedContext;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkflowApprovalBudgetTest {
    @TempDir
    Path workspace;

    @Test
    void directWorkflowApprovalUsesStageBudget() {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.getName()).thenReturn("test-provider");
        ExecutionContext executionContext = new ExecutionContext(
                provider, new com.zl.ai.gladosclaw.tools.ToolRegistry(), workspace.toString(),
                "test-model", 1, 128);
        ExecutionStageBudget budget = new ExecutionStageBudget(
                new ExecutionStageBudget.Limits(0, 0, 0, 0, 0, 0, 25, 100));
        executionContext.setStageBudget(budget);

        SharedContext shared = new SharedContext("approval test", "approval test");
        shared.setMeta("approvalCallback", (ApprovalCallback) ignored -> {
            try { Thread.sleep(200); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ApprovalCallback.ApprovalResult.approve("late");
        });

        WorkflowNode node = new WorkflowNode("approval", WorkflowNode.NodeType.SINGLE);
        node.setRequireApproval(true);
        WorkflowDefinition workflow = new WorkflowDefinition("approval-budget").addNode(node);

        CollaborationExecutorPool pool = new CollaborationExecutorPool(1, 1);
        try {
            new WorkflowEngine(pool).execute(workflow, shared, executionContext);
        } finally {
            pool.shutdown();
        }

        assertFalse(shared.getMeta("approvalCallback") == null);
        assertTrue((long) budget.snapshot().get("approvalTimeMs") >= 25);
    }
}
