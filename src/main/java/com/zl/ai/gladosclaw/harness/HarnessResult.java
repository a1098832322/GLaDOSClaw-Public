package com.zl.ai.gladosclaw.harness;

import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
/**
 * Harness 执行结果。
 */
public class HarnessResult {
    private HarnessStatus status;
    private String output = "";
    private String error;
    private String executionId;
    private int steps;
    private long tokensUsed;
    private long startedAt;
    private long completedAt;
    private final Map<String, Object> metadata = new HashMap<>();

    public static HarnessResult completed(String output, String executionId, int steps, long tokensUsed) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.COMPLETED;
        r.output = output;
        r.executionId = executionId;
        r.steps = steps;
        r.tokensUsed = tokensUsed;
        r.completedAt = System.currentTimeMillis();
        return r;
    }

    public static HarnessResult failed(String executionId, String error) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.FAILED;
        r.error = error;
        r.executionId = executionId;
        r.completedAt = System.currentTimeMillis();
        return r;
    }

    /**
     * 执行被中止的结果。
     *
     * <p>区别于 {@link #failed}：中止是调用方主动行为，不应被当作失败告警，
     * 但同样**绝不能**用 {@link #completed} 上报（ARCH-P2-01 终态一致性）。</p>
     */
    public static HarnessResult aborted(String executionId, String output, long partialTokens) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.ABORTED;
        r.output = output;
        r.executionId = executionId;
        r.tokensUsed = partialTokens;
        r.error = "执行已被中止";
        r.completedAt = System.currentTimeMillis();
        return r;
    }

    public static HarnessResult submitted(String executionId, String message) {
        HarnessResult r = new HarnessResult();
        r.status = HarnessStatus.RUNNING;
        r.output = message;
        r.executionId = executionId;
        r.startedAt = System.currentTimeMillis();
        return r;
    }

    public HarnessResult() {}

    public HarnessResult withMeta(String key, Object value) { metadata.put(key, value); return this; }
}
