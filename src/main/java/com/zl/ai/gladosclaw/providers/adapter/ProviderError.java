package com.zl.ai.gladosclaw.providers.adapter;

/**
 * 协议错误的可读形态（需求 §5.2 / §4.2）。
 *
 * @param code      机器码：HTTP 状态或供应商错误码（如 {@code InvalidApiKey}）
 * @param message   可直接展示的中文说明（已脱敏、已限长，不含凭证与原始响应）
 * @param retryable 是否值得换模型/重试；提交后失败必须为 false（避免重复计费）
 */
public record ProviderError(String code, String message, boolean retryable) {
}
