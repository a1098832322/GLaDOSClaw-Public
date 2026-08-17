package com.zl.ai.gladosclaw.harness;

/**
 * Harness 统一顶层接口：初始化（execute 前隐式）、执行、中止、状态、架构类型。
 */
public interface Harness {

    /**
     * 执行任务，返回最终结果。
     */
    HarnessResult execute(HarnessContext context) throws HarnessException;

    /**
     * 中止当前任务（优雅停止）。
     */
    void abort();

    /**
     * 获取当前状态。
     */
    HarnessStatus getStatus();

    /**
     * 获取架构类型。
     */
    ArchitectureType getType();
}
