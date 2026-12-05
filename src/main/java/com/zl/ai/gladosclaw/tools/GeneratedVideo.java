package com.zl.ai.gladosclaw.tools;

/**
 * 一次成功视频生成的结果（对话可见载体，需求 VGI-08）。
 *
 * <p>{@code videoReference} 是工作空间相对引用（{@code uploads/generated-videos/...}）；
 * 视频二进制单独保存在工作空间里，不进入会话 JSON、SSE 事件与浏览器历史持久化数据
 * （视频体积远大于图片，绝不内联 base64 进上下文）。前端把它解析为
 * {@code /api/files/...} 后经文件服务读取，复用同一套路径白名单与附件归属授权。</p>
 *
 * <p>{@code cost} 为预估总成本（元，= 秒单价 × 时长），未配置成本时为 {@code null}；
 * {@code durationSeconds} / {@code fps} 为可选元数据，未知时可为 {@code null}。</p>
 */
public record GeneratedVideo(String videoReference, String model, Double cost,
                             Integer durationSeconds, Integer fps) {
}
