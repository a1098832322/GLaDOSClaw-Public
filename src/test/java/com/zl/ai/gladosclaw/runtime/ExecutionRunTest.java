package com.zl.ai.gladosclaw.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExecutionRunTest {
    @Test
    void cancellationCannotBeCompletedByLateResult() {
        ExecutionRun run = ExecutionRun.create(0);
        assertTrue(run.requestCancel());
        assertEquals(ExecutionRun.State.CANCELLING, run.getState());
        assertFalse(run.complete());
        run.markAborted();
        assertEquals(ExecutionRun.State.ABORTED, run.getState());
    }

    @Test
    void successfulRunHasTerminalState() {
        ExecutionRun run = ExecutionRun.create(0);
        assertTrue(run.complete());
        assertTrue(run.isTerminal());
        assertFalse(run.fail());
    }
}
