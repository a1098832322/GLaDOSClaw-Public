package com.zl.ai.gladosclaw.multiagent;

/**
 * 单个任务的最小状态投影（ARCH-P1-02）。
 *
 * <p>{@code TaskBoardStore.load()} 每次调用都要在团队锁内做一次全字段深拷贝，
 * 对只需读取任务状态的热路径（如 {@code MultiAgentHarness.getStatus()} 状态轮询）
 * 是纯浪费。本投影只携带 {@code createdAt} 与 {@code status}，是不可变值，
 * 无暴露看板内部结构的风险。</p>
 */
public record TaskStatusSnapshot(long createdAt, TaskBoard.Status status) {}
