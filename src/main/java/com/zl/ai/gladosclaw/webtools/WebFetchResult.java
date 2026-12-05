package com.zl.ai.gladosclaw.webtools;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网页抓取的中间模型（厂商无关）。
 *
 * <p>{@link #toMap()} 保持与历史内置抓取完全一致的字段集合，便于工具层无感替换：
 * {@code url,status,extractor,truncated,length,text}。</p>
 */
public record WebFetchResult(String url,
                             int status,
                             String extractor,
                             boolean truncated,
                             int length,
                             String text,
                             String providerId) {

    /**
     * 转换为历史工具结果 Map（仅 6 个既有键，不包含 providerId）。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("url", url);
        map.put("status", status);
        map.put("extractor", extractor);
        map.put("truncated", truncated);
        map.put("length", length);
        map.put("text", text);
        return map;
    }
}
