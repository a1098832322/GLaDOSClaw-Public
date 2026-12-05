package com.zl.ai.gladosclaw.tools;

import java.util.List;

/**
 * 会产出图片的工具（生图等）。
 *
 * <p>图片产出与工具文本结果分开收集：执行期间累积，提交阶段由调用方一次性取走
 * （2）累积到轮次结果，最终挂在 assistant 消息上持久化。</p>
 *
 * <p>约束与 {@link ImageAttachingTool} 一致：实现必须线程隔离（工具实例为单例），
 * {@code drainGeneratedImages()} 必须取走即清空，避免上一轮结果泄漏到下一轮。</p>
 *
 * <p>产物必须是<b>工作空间相对文件引用</b>：生成图片先落盘并以引用返回，禁止把
 * data URL 交给会话持久化或 SSE——那会让历史文件与流事件体积随图片数量线性膨胀。</p>
 */
public interface ImageProducingTool {

    /** 取走本次执行累积的生成图（取走即清空）。 */
    List<GeneratedImage> drainGeneratedImages();
}
