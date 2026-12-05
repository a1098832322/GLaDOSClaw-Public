package com.zl.ai.gladosclaw.webtools;

/**
 * 集成描述符类别。
 *
 * <p>类别决定引擎走哪条映射分支（SEARCH 走结果数组、FETCH 走单对象正文），
 * 也决定 404 等错误文案。IMAGE / VIDEO 主要依赖 {@code poll} 段表达异步任务。</p>
 */
public enum IntegrationCategory {
    SEARCH,
    FETCH,
    IMAGE,
    VIDEO
}
