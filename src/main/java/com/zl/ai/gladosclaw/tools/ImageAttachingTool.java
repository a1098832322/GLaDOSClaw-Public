package com.zl.ai.gladosclaw.tools;

import java.util.List;

/**
 * 可回传多模态图片附件的工具接口。
 *
 * <p>工具在 {@link #execute} 执行期间把本次产生的图片路径登记到本接口的实现里，
 * {@code ToolInvocationService} 在<b>同一个 worker 线程</b>上调用完 {@code execute}
 * 之后立即通过 {@link #drainAttachedImages()} 取走并清空，再由 ReAct 回路把图片
 * 作为多模态内容追加到当前对话中。</p>
 *
 * <p>约束（与 {@code ParallelToolCallScheduler} 的"worker 线程只返回结果字符串、
 * 不写消息列表"契约一致）：</p>
 * <ul>
 *   <li>实现必须是线程隔离的（工具实例为单例，可能被多个会话并行调用）；</li>
 *   <li>{@link #drainAttachedImages()} 必须"取走即清空"，避免上一轮调用的图片
 *       泄漏到下一轮；</li>
 *   <li>传入路径必须是绝对路径（由工具自行解析并校验）。</li>
 * </ul>
 */
public interface ImageAttachingTool {

    /**
     * 取出并清空本次执行登记的图片绝对路径。
     *
     * <p>只返回调用线程自己登记的内容；未登记过时返回空列表。</p>
     *
     * @return 本次执行产生的图片绝对路径，按登记顺序
     */
    List<String> drainAttachedImages();
}
