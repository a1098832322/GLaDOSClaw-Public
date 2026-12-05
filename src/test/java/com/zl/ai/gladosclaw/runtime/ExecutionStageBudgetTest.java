package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionStageBudgetTest {
    @Test
    void keepsModelToolAndRetryBudgetsIndependent() {
        ExecutionStageBudget budget = new ExecutionStageBudget(new ExecutionStageBudget.Limits(2, 10, 1, 5, 1));
        assertTrue(budget.tryStartModel());
        assertTrue(budget.tryStartModel());
        assertFalse(budget.tryStartModel());
        assertTrue(budget.recordModelTokens(10));
        assertFalse(budget.recordModelTokens(1));
        assertTrue(budget.tryStartTool());
        assertFalse(budget.tryStartTool());
        assertFalse(budget.recordToolDuration(6));
        assertTrue(budget.tryRetry());
        assertFalse(budget.tryRetry());
    }

    @Test
    void enforcesApprovalBudgetsSeparately() {
        ExecutionStageBudget budget = new ExecutionStageBudget(
                new ExecutionStageBudget.Limits(0, 0, 0, 0, 5, 10, 20, 25));
        assertTrue(budget.approvalAllowed(10));
        assertTrue(budget.approvalAllowed(10));
        assertFalse(budget.approvalAllowed(6));
        assertEquals(26L, budget.snapshot().get("approvalTimeMs"));
    }
}
