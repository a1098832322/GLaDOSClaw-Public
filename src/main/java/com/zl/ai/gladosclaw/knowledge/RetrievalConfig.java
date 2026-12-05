package com.zl.ai.gladosclaw.knowledge;

/** 检索参数：向量 + 关键词混合检索的默认值。 */
public class RetrievalConfig {

    private int topK = 5;
    private double threshold = 0.35;
    private double keywordWeight = 0.3;

    public int getTopK() { return topK; }
    public void setTopK(int topK) { this.topK = topK; }

    public double getThreshold() { return threshold; }
    public void setThreshold(double threshold) { this.threshold = threshold; }

    public double getKeywordWeight() { return keywordWeight; }
    public void setKeywordWeight(double keywordWeight) { this.keywordWeight = keywordWeight; }
}
