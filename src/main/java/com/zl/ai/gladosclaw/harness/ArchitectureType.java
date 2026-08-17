package com.zl.ai.gladosclaw.harness;

/**
 * Harness 架构类型。
 */
public enum ArchitectureType {
    /** 循环驱动型：单 Agent while 循环持续调用 LLM 并执行工具 */
    LOOP,
    /** 图执行型：DAG 节点按依赖执行 */
    GRAPH,
    /** 微内核型：控制平面 + Worker 池 + 审批网关 + 资源预算 */
    MICROKERNEL,
    /** 多智能体型：Supervisor 拆解 + 专业 Agent 协作 */
    MULTI_AGENT
}
