package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.Message;

import java.util.ArrayList;
import java.util.List;

/**
 * 把视频生成产出挂到 assistant 消息上（需求 VGI-16）。
 *
 * <p>只写工作空间相对引用与元数据（模型 / 成本 / 时长 / 帧率），绝不写视频字节：
 * 会话 JSON 的体积不应该随视频数量线性增长。抽成独立方法是为了让"挂上去的到底是
 * 什么"可以被单元测试直接断言，与 {@link GeneratedImageAttachments} 同一套思路。</p>
 */
public final class GeneratedVideoAttachments {

    private GeneratedVideoAttachments() {
    }

    /**
     * 挂载生成视频引用与元数据。
     *
     * <p>空列表不写任何字段——不生成视频的轮次不应该在消息上留下空数组。</p>
     */
    public static void attach(Message message, List<GeneratedVideo> videos) {
        if (message == null || videos == null || videos.isEmpty()) return;
        List<String> references = new ArrayList<>(videos.size());
        List<Message.VideoMeta> metas = new ArrayList<>(videos.size());
        for (GeneratedVideo video : videos) {
            references.add(video.videoReference());
            metas.add(new Message.VideoMeta(video.model(), video.cost(),
                    video.durationSeconds(), video.fps()));
        }
        message.setVideos(references);
        message.setVideoMetas(metas);
    }
}
