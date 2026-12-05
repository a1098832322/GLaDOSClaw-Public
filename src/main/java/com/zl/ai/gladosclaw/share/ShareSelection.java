package com.zl.ai.gladosclaw.share;

import java.util.List;

/**
 * 导出选择（设计 §6.1）：provider 列表（自动带出其下模型）、额外模型、
 * 知识库 section 开关、环境配置开关、是否包含密钥、标签。
 *
 * <p>校验放在 {@link ShareExporter}（需要查本机配置判断模型归属），
 * 这里只承载选择数据。</p>
 */
public record ShareSelection(
        List<String> providers,
        List<String> extraModels,
        List<String> knowledgeBase,
        boolean environment,
        boolean includesSecrets,
        String label) {

    /** 兼容旧调用方：旧协议没有环境配置 section。 */
    public ShareSelection(List<String> providers, List<String> extraModels,
                          List<String> knowledgeBase, boolean includesSecrets,
                          String label) {
        this(providers, extraModels, knowledgeBase, false, includesSecrets, label);
    }

    /** 知识库 section 常量。 */
    public static final String KB_STORE = "store";
    public static final String KB_EMBEDDING = "embedding";

    public boolean includesStore() {
        return knowledgeBase != null && knowledgeBase.contains(KB_STORE);
    }

    public boolean includesEmbedding() {
        return knowledgeBase != null && knowledgeBase.contains(KB_EMBEDDING);
    }

    public boolean includesEnvironment() {
        return environment;
    }
}
