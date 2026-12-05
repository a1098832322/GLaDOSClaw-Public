package com.zl.ai.gladosclaw.knowledge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KeywordIndex 测试")
class KeywordIndexTest {

    @Test
    @DisplayName("空查询返回空列表，不崩")
    void search_BlankQueryReturnsEmptyList() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "hello world");

        assertTrue(index.search(null, 5).isEmpty());
        assertTrue(index.search("", 5).isEmpty());
        assertTrue(index.search("   ", 5).isEmpty());
    }

    @Test
    @DisplayName("空库查询不崩，返回空列表")
    void search_EmptyIndexReturnsEmptyList() {
        KeywordIndex index = new KeywordIndex();
        assertTrue(index.search("anything", 5).isEmpty());
    }

    @Test
    @DisplayName("覆盖全部查询词的分段排第一，分数落在 (0,1]")
    void search_FullCoverageRanksFirst() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc-full", "apple banana cherry");
        index.index("doc-partial", "apple only");
        index.index("doc-none", "unrelated text");

        List<Map.Entry<String, Double>> results = index.search("apple banana cherry", 10);

        assertFalse(results.isEmpty());
        assertEquals("doc-full", results.get(0).getKey());
        double top = results.get(0).getValue();
        assertTrue(top > 0 && top <= 1.0, "BM25 归一化分数应在 (0,1]，实际 " + top);

        List<Map.Entry<String, Double>> again = index.search("apple banana cherry", 10);
        assertEquals(again.get(0).getValue(), top, 0.0, "同一查询重复执行结果应稳定");
    }

    @Test
    @DisplayName("index 对同一 docId 重复调用会先移除旧 token，不留残留")
    void index_ReindexingSameDocRemovesStaleTokens() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "alpha");
        index.index("doc1", "beta");

        assertTrue(index.search("alpha", 5).isEmpty());
        List<Map.Entry<String, Double>> results = index.search("beta", 5);
        assertEquals(1, results.size());
        assertEquals("doc1", results.get(0).getKey());
    }

    @Test
    @DisplayName("remove 清除 docId 的所有 token 与原文")
    void remove_ClearsTokensAndText() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "hello world");
        index.remove("doc1");

        assertTrue(index.search("hello", 5).isEmpty());
        assertNull(index.text("doc1"));
        assertEquals(0, index.docCount());
    }

    @Test
    @DisplayName("remove 同步回退文档长度统计，不留幽灵分段")
    void remove_KeepsLengthStatsConsistent() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "知识库检索");
        index.index("doc2", "向量库检索");

        index.remove("doc1");

        assertEquals(1, index.docCount());
        // 剩下的 "向量库检索" 去重后是 4 个 bigram：向量/量库/库检/检索
        assertEquals(4.0, index.averageLength(), 0.0, "avgdl 应只统计剩余文档");
        assertTrue(index.search("知识库", 5).isEmpty());
        assertFalse(index.search("向量库", 5).isEmpty());
    }

    @Test
    @DisplayName("topK 限制返回数量")
    void search_RespectsTopKLimit() {
        KeywordIndex index = new KeywordIndex();
        for (int i = 0; i < 5; i++) {
            index.index("doc" + i, "common word" + i);
        }
        List<Map.Entry<String, Double>> results = index.search("common", 2);
        assertEquals(2, results.size());
    }

    @Test
    @DisplayName("中文按 2-gram 分词，能匹配部分重叠的查询")
    void search_ChineseTokenizedAsBigrams() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "知识库检索功能");

        List<Map.Entry<String, Double>> results = index.search("知识库", 5);
        assertFalse(results.isEmpty());
        assertEquals("doc1", results.get(0).getKey());
    }

    @Test
    @DisplayName("英文按空白分词且忽略大小写")
    void search_EnglishTokenizedCaseInsensitive() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "Hello World");

        List<Map.Entry<String, Double>> results = index.search("HELLO world", 5);
        assertFalse(results.isEmpty());
        assertEquals("doc1", results.get(0).getKey());
        assertTrue(results.get(0).getValue() > 0);
    }

    @Test
    @DisplayName("clear 清空所有索引")
    void clear_RemovesEverything() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc1", "hello");
        index.clear();

        assertTrue(index.search("hello", 5).isEmpty());
        assertNull(index.text("doc1"));
        assertEquals(0, index.docCount());
        assertEquals(0.0, index.averageLength(), 0.0);
    }

    @Test
    @DisplayName("分词：CJK 串不跨拉丁字母/标点组 bigram")
    void tokenize_DoesNotCrossCjkBoundary() {
        KeywordIndex index = new KeywordIndex();

        Set<String> mixed = index.tokenize("使用RAG");
        assertTrue(mixed.contains("使用"), "应保留 CJK bigram：" + mixed);
        assertTrue(mixed.contains("rag"), "应保留小写英文词：" + mixed);
        assertFalse(mixed.contains("用r"), "不应产生跨 CJK/拉丁的噪声词项：" + mixed);

        Set<String> punctuated = index.tokenize("文档。");
        assertTrue(punctuated.contains("文档"));
        assertFalse(punctuated.contains("档。"), "不应把标点组进 bigram：" + punctuated);
        assertFalse(punctuated.contains("档"), "串尾不应额外输出 unigram：" + punctuated);
    }

    @Test
    @DisplayName("分词：只有孤立单字才输出 unigram")
    void tokenize_EmitsUnigramOnlyForIsolatedChar() {
        KeywordIndex index = new KeywordIndex();

        assertEquals(Set.of("我"), index.tokenize("我"));
        assertEquals(Set.of("知识", "识库"), index.tokenize("知识库"));
        assertEquals(Set.of("我", "知识", "识库"), index.tokenize("我 知识库"));
    }

    @Test
    @DisplayName("BM25：罕见词的命中权重高于常见词")
    void search_RareTermOutranksCommonTerm() {
        KeywordIndex index = new KeywordIndex();
        for (int i = 0; i < 10; i++) {
            index.index("doc-common-" + i, "系统设计");
        }
        index.index("doc-rare", "熔断机制");

        List<Map.Entry<String, Double>> rareFirst = index.search("熔断 系统", 2);
        assertEquals("doc-rare", rareFirst.get(0).getKey(),
                "命中罕见词「熔断」应排在只命中高频词「系统」之前");
    }

    @Test
    @DisplayName("BM25：同等覆盖下短分段优先（长度归一化）")
    void search_ShorterDocumentWinsOnEqualCoverage() {
        KeywordIndex index = new KeywordIndex();
        index.index("doc-short", "系统");
        index.index("doc-long", "系统" + "的补充说明".repeat(8));

        List<Map.Entry<String, Double>> results = index.search("系统", 2);
        assertEquals("doc-short", results.get(0).getKey());
    }

    @Test
    @DisplayName("带文档过滤的检索在打分前生效，不占其它文档名额")
    void search_FilterAppliedBeforeTruncation() {
        KeywordIndex index = new KeywordIndex();
        for (int i = 0; i < 10; i++) {
            index.index("other-" + i, "知识库检索");
        }
        index.index("target", "知识库检索");

        List<Map.Entry<String, Double>> filtered = index.search("知识库检索", 1,
                docId -> docId.startsWith("target"));
        assertEquals(1, filtered.size());
        assertEquals("target", filtered.get(0).getKey());
    }
}
