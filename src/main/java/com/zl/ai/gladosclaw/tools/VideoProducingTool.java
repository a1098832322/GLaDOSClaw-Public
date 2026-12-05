package com.zl.ai.gladosclaw.tools;

import java.util.List;

/**
 * 会产出视频的工具（generate_video 等）。
 *
 * <p>视频产出与工具文本结果分开收集：执行期间累积，提交阶段由调用方一次性取走，
 * 最终挂到 assistant 消息上持久化。产物必须是<b>工作空间相对文件引用</b>（
 * {@code uploads/generated-videos/...}），视频本体落在工作空间、绝不进会话 JSON 或
 * SSE——视频体积远大于图片，内联会让历史与流事件体积失控（需求 VGI-16 元数据锚点）。</p>
 *
 * <p>约束与 {@link ImageProducingTool} 一致：实现必须线程隔离（工具实例为单例），
 * {@code drainGeneratedVideos()} 必须取走即清空，避免上一轮结果泄漏到下一轮。</p>
 */
public interface VideoProducingTool {

    /** 取走本次执行累积的生成视频（取走即清空）。 */
    List<GeneratedVideo> drainGeneratedVideos();
}
