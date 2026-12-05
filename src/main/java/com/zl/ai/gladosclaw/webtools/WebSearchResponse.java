package com.zl.ai.gladosclaw.webtools;

import java.util.List;

/**
 * 一次搜索的完整响应。
 *
 * @param query      原始查询
 * @param results    结果列表（空列表表示正常无结果）
 * @param providerId 提供方/描述符 id
 */
public record WebSearchResponse(String query, List<WebSearchResult> results, String providerId) {

    public WebSearchResponse {
        results = results == null ? List.of() : List.copyOf(results);
    }
}
