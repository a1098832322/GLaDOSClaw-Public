package com.zl.ai.gladosclaw.webtools;

import java.util.List;
import java.util.Map;

/**
 * 搜索结果的中间模型（厂商无关）。
 *
 * @param title     标题
 * @param url       链接
 * @param snippet   摘要片段
 * @param summary   较长摘要
 * @param content   正文（仅在 need_content 时）
 * @param siteName  站点名
 * @param date      发布日期
 * @param authority 权威度（原样保留数字/字符串语义）
 * @param score     排序分
 */
public record WebSearchResult(String title,
                              String url,
                              String snippet,
                              String summary,
                              String content,
                              String siteName,
                              String date,
                              Object authority,
                              Double score) {

    /**
     * 从通用 Map 构造（供老 Provider 适配与测试使用）。
     */
    public static WebSearchResult fromMap(Map<String, Object> map) {
        if (map == null) {
            return new WebSearchResult(null, null, null, null, null, null, null, null, null);
        }
        return new WebSearchResult(
                text(map.get("title")),
                text(map.get("url")),
                text(map.get("snippet")),
                text(map.get("summary")),
                text(map.get("content")),
                text(map.get("siteName")),
                text(map.get("date")),
                map.get("authority"),
                toDouble(map.get("score")));
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof String s ? s : String.valueOf(value);
    }

    private static Double toDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
