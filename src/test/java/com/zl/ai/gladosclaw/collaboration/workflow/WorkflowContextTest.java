package com.zl.ai.gladosclaw.collaboration.workflow;

import com.zl.ai.gladosclaw.collaboration.SharedContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkflowContextTest {

    @Test
    void reservesNoMoreThanTheConfiguredExecutionLimit() throws Exception {
        WorkflowContext context = new WorkflowContext(new SharedContext(), null);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                calls.add(() -> context.tryReserveNodeExecution(7));
            }
            List<Future<Boolean>> results = executor.invokeAll(calls);
            long accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    accepted++;
                }
            }
            assertEquals(7, accepted);
        } finally {
            executor.shutdownNow();
        }
    }
}
