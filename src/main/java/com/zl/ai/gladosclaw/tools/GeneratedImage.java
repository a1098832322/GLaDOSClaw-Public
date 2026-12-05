package com.zl.ai.gladosclaw.tools;

/**
 * 一次成功生图的结果（对话可见载体）。
 *
 * <p>{@code imageReference} 是工作空间相对引用（{@code uploads/generated-images/...}）；
 * 图片二进制单独保存在工作空间里，不进入会话 JSON、SSE 事件与浏览器历史持久化数据。
 * 前端把它解析为 {@code /api/files/...} 后经文件服务读取，复用同一套路径白名单与
 * 附件归属授权。</p>
 *
 * <p>{@code cost} 为预估总成本（元），未配置成本时为 {@code null}。</p>
 */
public record GeneratedImage(String imageReference, String model, Double cost) {
}
