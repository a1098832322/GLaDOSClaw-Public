package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.bus.OutboundAttachment;

import java.util.List;

/**
 * 可登记出站附件的工具接口（FR-BOT-M04）。
 *
 * <p>与 {@link ImageAttachingTool} 对称，但语义不同：{@code ImageAttachingTool} 回传的图片
 * 是给<b>模型看</b>的多模态内容；本接口登记的是明确要<b>发给用户</b>的产出物。</p>
 *
 * <p>这个区分是安全边界的一部分：普通工具读取到的文件不会自动发送，只有工具显式登记为
 * "本轮可外发产出物"才会进入 BOT 出站附件，避免模型把任意读取结果当成可外发文件。</p>
 *
 * <p>约束（与 {@code ParallelToolCallScheduler} 的 worker 线程契约一致）：</p>
 * <ul>
 *   <li>实现必须线程隔离（工具实例为单例，可能被多个会话并行调用）；</li>
 *   <li>{@link #drainOutboundAttachments()} 必须"取走即清空"，避免同一文件在后续轮次重复发送；</li>
 *   <li>登记的附件仍需通过 {@code OutboundMediaPolicy} 校验后才会真正发送。</li>
 * </ul>
 */
public interface OutboundAttachmentProducer {

    /**
     * 取出并清空本次执行登记的出站附件。
     *
     * @return 本次执行登记的附件，按登记顺序；未登记过时返回空列表
     */
    List<OutboundAttachment> drainOutboundAttachments();
}
