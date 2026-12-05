package com.zl.ai.gladosclaw.webtools;

import java.util.List;
import java.util.Map;

/**
 * 厂商无关的搜索提供方（需求 §4 / P0）。
 *
 * <p>工具层只依赖本接口；Brave、DeepSeek 与任意声明式描述符都实现它。
 * 能力自述（{@link #capabilities()}）决定动态工具描述与参数，避免向模型
 * 承诺实际不支持的字段（例如日期、正文）。</p>
 */
public interface WebSearchProvider {

    /** 提供方 id（与描述符 id 或内置标识一致）。 */
    String id();

    /** 展示名称。 */
    String displayName();

    /** 能力自述；实现必须返回非空对象。 */
    IntegrationDescriptor.CapabilitiesSpec capabilities();

    /**
     * 模型可见的额外参数（query / count 之外）。
     *
     * <p>返回空列表表示没有额外参数。</p>
     */
    List<IntegrationDescriptor.ArgumentSpec> extraArguments();

    /** 未显式指定 count 时使用的默认条数。 */
    int defaultCount();

    /**
     * 执行一次搜索。
     *
     * @param query 搜索词
     * @param count 期望条数；{@code 0} 表示使用提供方默认值
     * @param extra 额外参数（{@link #extraArguments()} 声明的字段）
     */
    WebSearchResponse search(String query, int count, Map<String, Object> extra)
            throws WebToolException;

    /**
     * 带运行时选项的搜索。默认委托给三参数版本。
     *
     * <p>选项仅用于 REST 测试链路传递内网确认（{@code privateConfirmation}），
     * 普通工具调用不传。</p>
     */
    default WebSearchResponse search(String query, int count, Map<String, Object> extra,
                                     Map<String, Object> options) throws WebToolException {
        return search(query, count, extra);
    }
}
