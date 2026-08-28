package com.zl.ai.gladosclaw.harness.microkernel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourceBudgetTest {
    @Test
    void reservationsPreventConcurrentOverCommitAndSettleRemainder() {
        ResourceBudget budget = new ResourceBudget(100, 0);
        assertEquals(60, budget.reserve(60));
        assertEquals(-1, budget.reserve(50));
        budget.settle(60, 40);
        assertEquals(40, budget.getTokensUsed());
        assertEquals(20, budget.getTokensReleased());
        assertEquals(50, budget.reserve(50));
        assertTrue(budget.getTokensReserved() <= 50);
    }
}
