package com.zl.ai.gladosclaw.knowledge;

/** 文本分段参数。 */
public class ChunkingConfig {

    private int maxChars = 800;
    private int overlap = 100;

    public int getMaxChars() { return maxChars; }
    public void setMaxChars(int maxChars) { this.maxChars = maxChars; }

    public int getOverlap() { return overlap; }
    public void setOverlap(int overlap) { this.overlap = overlap; }
}
