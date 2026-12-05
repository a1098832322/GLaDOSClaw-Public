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
import lombok.Getter;

/**
 * Harness 异步执行封装：executionId + Future + 状态轮询。
 */
public class HarnessExecution {

    @Getter
    private final String id;
    @Getter
    private final Harness harness;
    @Getter
    private final HarnessContext context;
    private volatile HarnessStatus status;
    @Getter
    private volatile HarnessResult result;
    private Future<?> future;
    @Getter
    private final long startedAt = System.currentTimeMillis();
    private final ExecutionEventStore eventStore;
    private final AtomicLong eventSequence = new AtomicLong();
    @Getter
    private final ExecutionRecord executionRecord;

    private static final com.zl.ai.gladosclaw.logger.GladosClawLogger logger =
            com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("harness");

    /** 事件存储累计失败次数（可观测指标）。 */
    private final AtomicLong eventStoreFailures = new AtomicLong();

    /** 事件存储是否已降级。 */
    private final java.util.concurrent.atomic.AtomicBoolean eventStoreDegraded =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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
                    (java.util.function.Consumer<ExecutionEvent>) this::appendEventSafely);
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

    public HarnessStatus getStatusDirect() { return status; }

    public java.util.List<ExecutionEvent> getEvents() { return eventStore.events(id); }

    /**
     * 发送执行事件。
     *
     * <p>事件持久化失败不阻断执行控制（丢审计不应杀掉任务），但**必须可见**：
     * 此前这里是静默空 catch，本类连 logger 都没有，磁盘满/权限拒绝/JSONL 损坏时
     * 执行记录会无声缺失，调用方仍以为一切正常（ARCH-P1-06）。现在失败会记日志、
     * 计数并置降级标记，可通过 {@link #isEventStoreDegraded()} 与
     * {@link #getEventStoreFailures()} 观测。</p>
     */
    private void emit(ExecutionEventType type, Map<String, Object> payload) {
        ExecutionEvent event = new ExecutionEvent(UUID.randomUUID().toString(), id,
                eventSequence.incrementAndGet(), System.currentTimeMillis(), type, payload);
        appendEventSafely(event);
        try {
            executionRecord.apply(event);
        } catch (RuntimeException e) {
            // 内存记录同样只是观测层，但不能让它打断 start()/执行流程
            logger.warn("Failed to apply execution event to in-memory record",
                    Map.of("executionId", id, "event", type.name(),
                            "error", String.valueOf(e.getMessage())));
        }
    }

    /**
     * 写入事件存储，失败时降级而不抛出。
     *
     * <p>构造器暴露给 {@code executionEventSink} 的消费者也走这里，避免把
     * 持久化异常抛回给调用方。</p>
     */
    private void appendEventSafely(ExecutionEvent event) {
        try {
            eventStore.append(event);
        } catch (RuntimeException e) {
            long failures = eventStoreFailures.incrementAndGet();
            // 只在首次降级时打 warn，避免高频事件刷屏；后续失败仅累加计数
            if (eventStoreDegraded.compareAndSet(false, true)) {
                logger.warn("Execution event store unavailable, execution continues without audit trail",
                        Map.of("executionId", id, "event", String.valueOf(event.type()),
                                "failures", failures,
                                "error", String.valueOf(e.getMessage())));
            } else {
                logger.debug("Execution event store still failing",
                        Map.of("executionId", id, "failures", failures));
            }
        }
    }

    /** 事件存储是否已降级（至少一次写入失败且尚未恢复）。 */
    public boolean isEventStoreDegraded() {
        return eventStoreDegraded.get();
    }

    /** 事件存储累计失败次数，便于接入指标/告警。 */
    public long getEventStoreFailures() {
        return eventStoreFailures.get();
    }

}
