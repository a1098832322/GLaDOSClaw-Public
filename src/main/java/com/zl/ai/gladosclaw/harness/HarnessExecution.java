package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.multiagent.TeamConcurrencyManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Map;
import java.util.UUID;
import com.zl.ai.gladosclaw.runtime.ExecutionEvent;
import com.zl.ai.gladosclaw.runtime.ExecutionEventStore;
import com.zl.ai.gladosclaw.runtime.ExecutionEventType;
import com.zl.ai.gladosclaw.runtime.ExecutionRecord;

/**
 * Harness 异步执行封装：executionId + Future + 状态轮询。
 */
public class HarnessExecution {

    private final String id;
    private final Harness harness;
    private final HarnessContext context;
    private volatile HarnessStatus status;
    private volatile HarnessResult result;
    private Future<?> future;
    private final long startedAt = System.currentTimeMillis();
    private final ExecutionEventStore eventStore;
    private final AtomicLong eventSequence = new AtomicLong();
    private final ExecutionRecord executionRecord;

    public HarnessExecution(String id, Harness harness, HarnessContext context) {
        this(id, harness, context, ignored -> { });
    }

    public HarnessExecution(String id, Harness harness, HarnessContext context,
                            ExecutionEventStore eventStore) {
        this.id = id;
        this.harness = harness;
        this.context = context;
        this.status = HarnessStatus.IDLE;
        this.eventStore = eventStore == null ? ignored -> { } : eventStore;
        this.executionRecord = new ExecutionRecord(id, null, context == null ? null : context.getSessionKey(),
                harness == null ? null : harness.getType());
        if (context != null) {
            context.getMetadata().put("executionId", id);
            context.getMetadata().put("executionEventSink",
                    (java.util.function.Consumer<ExecutionEvent>) this.eventStore::append);
        }
    }

    /** 在后台线程启动执行 */
    public void start(ExecutorService executor) {
        this.status = HarnessStatus.RUNNING;
        emit(ExecutionEventType.EXECUTION_STARTED, Map.of("harness", harness.getType().name()));
        this.future = executor.submit(() -> {
            String teamId = context.getMetadata().get("teamId") instanceof String value ? value : null;
            String previousTeamId = TeamConcurrencyManager.currentTeamId();
            if (teamId != null) TeamConcurrencyManager.setCurrentTeamId(teamId);
            try {
                result = harness.execute(context);
                if (result != null) status = result.getStatus();
                emit(status == HarnessStatus.COMPLETED
                                ? ExecutionEventType.EXECUTION_COMPLETED
                                : status == HarnessStatus.ABORTED
                                ? ExecutionEventType.EXECUTION_CANCELLED
                                : ExecutionEventType.EXECUTION_FAILED,
                        Map.of("status", status.name()));
            } catch (Exception e) {
                status = HarnessStatus.FAILED;
                result = HarnessResult.failed(id, String.valueOf(e.getMessage()));
                emit(ExecutionEventType.EXECUTION_FAILED,
                        Map.of("error", String.valueOf(e.getMessage())));
            } finally {
                if (teamId != null) {
                    if (previousTeamId == null || previousTeamId.isBlank()) {
                        TeamConcurrencyManager.clearCurrentTeamId();
                    } else {
                        TeamConcurrencyManager.setCurrentTeamId(previousTeamId);
                    }
                }
            }
        });
    }

    /** 轮询状态（后台线程完成后自动刷新） */
    public HarnessStatus getStatus() {
        if (status == HarnessStatus.RUNNING && future != null && future.isDone()) {
            status = result != null ? result.getStatus() : HarnessStatus.FAILED;
        }
        return status;
    }

    /** 阻塞等待执行完成（超时返回当前状态） */
    public HarnessResult await(long timeoutMs) {
        if (future != null) {
            try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // 超时或中断：返回当前状态
            }
        }
        return result;
    }

    public void abort() {
        emit(ExecutionEventType.EXECUTION_CANCEL_REQUESTED, Map.of());
        harness.abort();
        if (future != null) future.cancel(true);
    }

    public String getId() { return id; }
    public Harness getHarness() { return harness; }
    public HarnessContext getContext() { return context; }
    public HarnessResult getResult() { return result; }
    public long getStartedAt() { return startedAt; }
    public HarnessStatus getStatusDirect() { return status; }

    public java.util.List<ExecutionEvent> getEvents() { return eventStore.events(id); }

    private void emit(ExecutionEventType type, Map<String, Object> payload) {
        ExecutionEvent event = new ExecutionEvent(UUID.randomUUID().toString(), id,
                eventSequence.incrementAndGet(), System.currentTimeMillis(), type, payload);
        try {
            eventStore.append(event);
        } catch (RuntimeException ignored) {
            // Event persistence is observational; execution control remains live.
        }
        executionRecord.apply(event);
    }

    public ExecutionRecord getExecutionRecord() { return executionRecord; }
}
