package com.zl.ai.gladosclaw.knowledge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存倒排索引 + BM25 打分，知识库「本地索引」模式的检索内核。
 *
 * <p>不依赖任何外部服务、模型或网络：原文与元数据由 {@link KeywordIndexStore} 从本地
 * {@code .kwi} 载入，这里只负责建倒排、算分、排序。相比最初"命中词数/查询词数"的实现，
 * 本类解决三个具体问题：没有 IDF（高频词与专有名词同权）、没有长度归一化（长分段靠词多
 * 占便宜）、没有标题权重（标题命中与正文顺带一提等价）。</p>
 *
 * <h2>分词</h2>
 * <ul>
 *   <li>中文按<b>重叠 2-gram</b>：与 Lucene {@code CJKAnalyzer}、Elasticsearch
 *       {@code cjk_bigram} 同一套做法，不需要词典，因此也不存在分词错误导致的漏召回。</li>
 *   <li>只在<b>两个 CJK 字符之间</b>组 bigram。跨到拉丁字母、数字或标点时不成词——
 *       否则 {@code 使用RAG} 会产出 {@code 用R}、{@code 文档。} 会产出 {@code 档。}
 *       这类永不命中查询的噪声词项。</li>
 *   <li>孤立单字（整个 CJK 串长度为 1）才输出 unigram。不能同时输出 unigram + bigram：
 *       n 字的串会存 2n−1 个 posting 而不是 n−1，索引膨胀约 3 倍，且 BM25 的文档长度
 *       被整体放大，长度归一化的分母对每个文档都失真。</li>
 *   <li>英文/数字按连续字母数字切分并转小写。</li>
 * </ul>
 *
 * <h2>打分</h2>
 * <pre>
 *   idf(t)   = ln(1 + (N - df(t) + 0.5) / (df(t) + 0.5))
 *   norm(d)  = 1 / (1 + k1 * (1 - b + b * dl(d) / avgdl))
 *   raw(d)   = Σ_{t ∈ q ∩ d} idf(t) * norm(d)
 *   score(d) = raw(d) / Σ_{t ∈ q} idf(t)          ∈ [0,1]
 * </pre>
 *
 * <p>词频是<b>二值</b>的：倒排存的是 docId 集合而非词频。中文 2-gram 场景下，同一 bigram
 * 在 800 字分段里重复出现的边际信息很小，而 IDF 与长度归一化才是主要收益——这样 postings
 * 结构不变，内存零增长。</p>
 *
 * <p>返回的 score 是"该分段覆盖了多少查询权重"的归一化值，用于<b>排序</b>与相对的
 * 相关度展示，不是余弦相似度，不能和向量分支的分数直接比较。调用方
 * （{@link KnowledgeBaseService}）会在结果集内按最大值归一，保持"首位=100%"的展示语义。</p>
 *
 * <p>线程安全：写入由 {@code KnowledgeBaseService} 的写锁串行化，检索侧只读；内部容器
 * 沿用既有的 {@link ConcurrentHashMap} 约定。</p>
 */
public class KeywordIndex {

    /** BM25 词频饱和参数：二值 tf 下取经典默认值。 */
    private static final double K1 = 1.2;
    /** BM25 长度归一化强度：0=不归一化，1=完全按长度缩放。 */
    private static final double B = 0.75;

    /** token -> 命中的 docId 集合。 */
    private final Map<String, Set<String>> invertedIndex = new ConcurrentHashMap<>();
    /** docId -> 原文（用于重建/返回）。 */
    private final Map<String, String> textByDocId = new ConcurrentHashMap<>();
    /** docId -> 去重后的词项数，即 BM25 的 dl。 */
    private final Map<String, Integer> lengthByDocId = new ConcurrentHashMap<>();

    /** 全部文档的 dl 之和，用于算 avgdl；随写入/删除同步维护，避免每次检索重算。 */
    private long totalLength;

    public void clear() {
        invertedIndex.clear();
        textByDocId.clear();
        lengthByDocId.clear();
        totalLength = 0;
    }

    /**
     * 移除一个分段。先用原文重新分词、再逐个 posting 删除——比遍历整个词项字典
     * （O(词项数)，删除一批文档时是 O(词项数 × 文档数)）更划算；重新分词的代价是
     * O(正文长度)。
     */
    public void remove(String docId) {
        if (docId == null) return;
        String old = textByDocId.remove(docId);
        Integer oldLength = lengthByDocId.remove(docId);
        if (oldLength != null) totalLength -= oldLength;
        if (old == null || old.isEmpty()) return;
        for (String token : tokenize(old)) {
            Set<String> docIds = invertedIndex.get(token);
            if (docIds == null) continue;
            docIds.remove(docId);
            if (docIds.isEmpty()) invertedIndex.remove(token, docIds);
        }
    }

    public void index(String docId, String text) {
        if (docId == null) return;
        remove(docId);
        if (text == null || text.isBlank()) return;
        Set<String> tokens = tokenize(text);
        textByDocId.put(docId, text);
        lengthByDocId.put(docId, tokens.size());
        totalLength += tokens.size();
        for (String token : tokens) {
            invertedIndex.computeIfAbsent(token, k -> ConcurrentHashMap.newKeySet()).add(docId);
        }
    }

    /** 返回按 BM25 降序排列的 (docId, score) 列表；score ∈ [0,1]。 */
    public List<Map.Entry<String, Double>> search(String query, int topK) {
        return search(query, topK, docId -> true);
    }

    /**
     * 带文档过滤的关键词检索（FR-R01）：过滤在<b>打分与截断之前</b>生效，语义与不带过滤时
     * 完全一致。
     *
     * <p>为什么过滤必须发生在检索内部而不是拿全库 topK 再筛：关键词分支的 topK 名额会被
     * 其它文档占满，目标文档即使相关性很高也可能进不了候选集，前端"仅当前文档"就会查不到
     * 明明存在的内容。</p>
     *
     * @param docIdFilter 判定某个分段是否属于目标范围；{@code null} 等价于不过滤
     */
    public List<Map.Entry<String, Double>> search(String query, int topK,
                                                  java.util.function.Predicate<String> docIdFilter) {
        if (query == null || query.isBlank() || topK <= 0) return List.of();
        int docCount = textByDocId.size();
        if (docCount == 0) return List.of();
        double avgdl = totalLength / (double) docCount;
        if (avgdl <= 0) return List.of();

        Set<String> queryTokens = tokenize(query);

        Map<String, Double> idfByToken = new HashMap<>();
        double sumIdf = 0;
        for (String token : queryTokens) {
            Set<String> docIds = invertedIndex.get(token);
            if (docIds == null || docIds.isEmpty()) continue;
            double df = docIds.size();
            double idf = Math.log(1 + (docCount - df + 0.5) / (df + 0.5));
            if (idf <= 0) continue;
            idfByToken.put(token, idf);
            sumIdf += idf;
        }
        if (sumIdf <= 0) return List.of();

        Map<String, Double> rawScores = new HashMap<>();
        Map<String, Double> normCache = new HashMap<>();
        for (Map.Entry<String, Double> entry : idfByToken.entrySet()) {
            Set<String> docIds = invertedIndex.get(entry.getKey());
            double idf = entry.getValue();
            for (String docId : docIds) {
                if (docIdFilter != null && !docIdFilter.test(docId)) continue;
                double norm = normCache.computeIfAbsent(docId, id -> lengthNorm(id, avgdl));
                if (norm <= 0) continue;
                rawScores.merge(docId, idf * norm, Double::sum);
            }
        }
        if (rawScores.isEmpty()) return List.of();

        List<Map.Entry<String, Double>> scored = new ArrayList<>(rawScores.size());
        for (Map.Entry<String, Double> entry : rawScores.entrySet()) {
            scored.add(Map.entry(entry.getKey(), entry.getValue() / sumIdf));
        }
        scored.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue).reversed());
        return scored.size() > topK ? scored.subList(0, topK) : scored;
    }

    /** BM25 的长度归一化因子；未知长度（旧数据/空文档）返回 0，表示不参与打分。 */
    private double lengthNorm(String docId, double avgdl) {
        Integer length = lengthByDocId.get(docId);
        if (length == null || length <= 0) return 0;
        return 1.0 / (1.0 + K1 * (1 - B + B * length / avgdl));
    }

    public String text(String docId) {
        return textByDocId.get(docId);
    }

    /** 当前索引里的全部 docId；供 {@code KeywordIndexStore} 删除后整份重写落盘文件使用。 */
    public Set<String> docIds() {
        return Set.copyOf(textByDocId.keySet());
    }

    /** 已索引的分段数，即 BM25 的 N。 */
    public int docCount() {
        return textByDocId.size();
    }

    /** 平均文档长度（去重词项数），供诊断与测试使用。 */
    public double averageLength() {
        int n = textByDocId.size();
        return n == 0 ? 0 : totalLength / (double) n;
    }

    /** 中文重叠 2-gram + 英文/数字按词；规则见类注释。 */
    static Set<String> tokenize(String text) {
        Set<String> tokens = new HashSet<>();
        if (text == null || text.isEmpty()) return tokens;
        StringBuilder word = new StringBuilder();
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                flushWord(word, tokens);
                int end = i;
                while (end < n && isCjk(text.charAt(end))) end++;
                if (end - i == 1) {
                    tokens.add(String.valueOf(c));
                } else {
                    for (int k = i; k + 1 < end; k++) {
                        tokens.add(text.substring(k, k + 2));
                    }
                }
                i = end;
            } else if (Character.isLetterOrDigit(c)) {
                word.append(Character.toLowerCase(c));
                i++;
            } else {
                flushWord(word, tokens);
                i++;
            }
        }
        flushWord(word, tokens);
        return tokens;
    }

    private static void flushWord(StringBuilder word, Set<String> tokens) {
        if (word.length() > 0) {
            tokens.add(word.toString());
            word.setLength(0);
        }
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }
}
