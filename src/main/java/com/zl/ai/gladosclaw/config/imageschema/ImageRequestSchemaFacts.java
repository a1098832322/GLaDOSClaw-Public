package com.zl.ai.gladosclaw.config.imageschema;

/**
 * 从百炼新版多模态校验实现提炼的模型名分组事实（迁移期兼容）。
 *
 * <p>Phase 1 的 {@code deriveFrom} 需要复刻
 * {@code QwenImageProtocol.validateParams} 的按模型名分组行为
 * （qwen-image / wan2.6 前缀），这里集中收口避免 schema 包反向依赖
 * providers 包。这些分组最终应由显式 Schema 声明取代——
 * <b>两处必须同步修改</b>：改这里就要改
 * {@code providers/adapter/QwenImageProtocol.java}。</p>
 */
final class ImageRequestSchemaFacts {

    private ImageRequestSchemaFacts() {
    }

    /** 是否为 qwen-image 系列模型（新版多模态协议）。 */
    static boolean isQwenImageModel(String model) {
        return model != null && model.startsWith("qwen-image");
    }

    /** 是否为 qwen-image 3.0 系列（3.0 / 3.0-pro）。 */
    static boolean isQwenImage30(String model) {
        return model != null && model.startsWith("qwen-image-3");
    }

    /** 是否为 wan2.6 系列。 */
    static boolean isWan26(String model) {
        return model != null && model.startsWith("wan2.6");
    }
}
