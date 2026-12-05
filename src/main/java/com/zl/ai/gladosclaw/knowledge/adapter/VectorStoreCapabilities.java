package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.Set;

/**
 * 向量库能力声明（§4.2）。调用方（Service/Handler）据此分支，<b>禁止</b>出现
 * {@code if ("pinecone".equals(type))} 这类按类型名字面量判断的代码——差异必须
 * 先在某个适配器的能力声明里体现，再由调用方按能力分支处理。
 *
 * @param idKind            主键类型
 * @param layout            知识库落位方式
 * @param naming            物理名合法性规则
 * @param scroll            能否分批读全量（本地关键词索引重建依赖）
 * @param discover          能否列出物理集合（导入未登记知识库依赖）
 * @param readAfterWrite    写入返回后是否立即可检索；false 时前端提示"数秒后可检索"
 * @param filterOps         支持的过滤运算集合
 * @param filterNeedsIndex  过滤字段是否需要预建索引（建库时顺带建好）
 * @param maxBatchSize      单次 upsert 批大小上限，Service 据此切批
 * @param maxTopK           单次检索返回条数上限
 * @param maxDimension      支持的最大向量维度
 */
public record VectorStoreCapabilities(
        IdKind idKind,
        Layout layout,
        NamingRule naming,
        boolean scroll,
        boolean discover,
        boolean readAfterWrite,
        Set<FilterOp> filterOps,
        boolean filterNeedsIndex,
        int maxBatchSize,
        int maxTopK,
        int maxDimension) {
}
