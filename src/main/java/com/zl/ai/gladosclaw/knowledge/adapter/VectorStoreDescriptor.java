package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.List;
import java.util.function.Supplier;

/**
 * 向量库类型描述符（§4.1）：类型元数据——展示名、分组、配置字段 Schema、
 * 能力声明、工厂。<b>不负责</b>运行时状态（那是适配器实例的事）。
 *
 * @param type        配置里存的类型字符串（"qdrant" / "milvus" / ...）
 * @param displayName 展示名（"Qdrant"）
 * @param group       分组，前端下拉按组分 optgroup
 * @param fields      配置字段 Schema，前端动态渲染 + 后端统一脱敏/必填校验
 * @param capabilities 能力声明
 * @param factory     适配器工厂（每次切换/测试连接都应取一个新实例）
 */
public record VectorStoreDescriptor(
        String type,
        String displayName,
        StoreGroup group,
        List<StoreFieldSpec> fields,
        VectorStoreCapabilities capabilities,
        Supplier<VectorStoreAdapter> factory) {
}
