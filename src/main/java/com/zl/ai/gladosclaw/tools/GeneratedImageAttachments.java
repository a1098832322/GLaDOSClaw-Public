package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.Message;

import java.util.ArrayList;
import java.util.List;

/**
 * 把生图产出挂到 assistant 消息上（需求 §4.3）。
 *
 * <p>只写工作空间相对引用与元数据，绝不写图片字节：会话 JSON 的体积不应该随生图
 * 数量线性增长。抽成独立方法是为了让"挂上去的到底是什么"可以被单元测试直接断言，
 * 而不是只能靠读 {@code MessageRouter} 的实现来判断。</p>
 */
public final class GeneratedImageAttachments {

    private GeneratedImageAttachments() {
    }

    /**
     * 挂载生成图引用与元数据。
     *
     * <p>空列表不写任何字段——不生成图片的轮次不应该在消息上留下空数组。</p>
     */
    public static void attach(Message message, List<GeneratedImage> images) {
        if (message == null || images == null || images.isEmpty()) return;
        List<String> references = new ArrayList<>(images.size());
        List<Message.ImageMeta> metas = new ArrayList<>(images.size());
        for (GeneratedImage image : images) {
            references.add(image.imageReference());
            metas.add(new Message.ImageMeta(image.model(), image.cost()));
        }
        message.setImages(references);
        message.setImageMetas(metas);
    }
}
