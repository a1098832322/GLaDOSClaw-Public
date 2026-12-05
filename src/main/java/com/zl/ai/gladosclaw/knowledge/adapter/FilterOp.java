package com.zl.ai.gladosclaw.knowledge.adapter;

/**
 * 元数据过滤支持的运算（§4.2/§4.7）。首批只需 {@code EQ}/{@code IN}/{@code AND}，
 * 不在适配器 {@link VectorStoreCapabilities#filterOps()} 声明范围内的运算
 * 必须抛 {@code store_capability_missing}，不得静默忽略过滤条件。
 */
public enum FilterOp {
    EQ,
    IN,
    AND
}
