package com.zl.ai.gladosclaw.webtools;

import java.util.Map;

/**
 * 厂商无关的网页抓取提供方（需求 §4 / P0）。
 *
 * <p>内置实现继续使用本地 SSRF 防护；目标经 {@link PrivateNetworkPolicy#assess(String)}
 * 评估为内网/回环时必须由用户确认（{@code privateConfirmation}）才放行，云元数据
 * 地址永久硬禁。声明式实现把 URL 交给外部服务，因此执行前必须由
 * {@link PrivateNetworkPolicy#assessExternalFetchTarget(String)}
 * 做外部抓取目标校验。</p>
 */
public interface WebFetchProvider {

    /** 提供方 id（与描述符 id 或内置标识一致）。 */
    String id();

    /** 展示名称。 */
    String displayName();

    /**
     * 抓取网页并返回统一结果。
     *
     * @param url      目标 URL
     * @param maxChars 最大返回字符数；{@code <= 0} 表示使用提供方默认值
     */
    WebFetchResult fetch(String url, int maxChars) throws WebToolException;

    /**
     * 带运行时选项的抓取。默认委托给两参数版本。
     *
     * <p>选项仅用于 REST 测试链路传递内网确认（{@code privateConfirmation}），
     * 普通工具调用不传。</p>
     */
    default WebFetchResult fetch(String url, int maxChars, Map<String, Object> options)
            throws WebToolException {
        return fetch(url, maxChars);
    }
}
