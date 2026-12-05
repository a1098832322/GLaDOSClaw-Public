package com.zl.ai.gladosclaw.providers;

import java.util.List;

/**
 * 声明式 IMAGE / VIDEO 集成接入生成运行时的桥接接口（需求 §13 P5 / 验收 WT-01）。
 *
 * <p>定义在 {@code providers} 包、实现放在 {@code webtools} 包，避免
 * {@code providers -> webtools} 的包循环。服务层只把<b>显式点名</b>的模型交给该桥接：
 * 集成不参与默认自动选型，未点名时不会产生任何上游请求与费用。</p>
 */
public interface MediaGenerationBridge {

    /** 已保存的 IMAGE 集成描述符（模型名 = 描述符 id）。 */
    List<ImageGenerationService.ImageModelInfo> listImageModels();

    /** 已保存的 VIDEO 集成描述符（模型名 = 描述符 id）。 */
    List<VideoGenerationService.VideoModelInfo> listVideoModels();

    /** 指定名字是否为已保存的 IMAGE 集成。 */
    boolean supportsImageModel(String modelName);

    /** 指定名字是否为已保存的 VIDEO 集成。 */
    boolean supportsVideoModel(String modelName);

    /** 该 IMAGE 集成是否为异步轮询（声明了 poll）。 */
    boolean isAsyncImageModel(String modelName);

    /** 该 VIDEO 集成是否为异步轮询（声明了 poll）。 */
    boolean isAsyncVideoModel(String modelName);

    /** 按集成描述符执行一次生图；结果 {@code modelUsed} 为集成 id、成本未知为 null。 */
    ImageGenerationResult generateImage(String modelName, ImageGenerationRequest request) throws Exception;

    /** 按集成描述符执行一次视频生成；结果 {@code modelUsed} 为集成 id、成本未知为 null。 */
    VideoGenerationResult generateVideo(String modelName, VideoGenerationRequest request) throws Exception;
}
