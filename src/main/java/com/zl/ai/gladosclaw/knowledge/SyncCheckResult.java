package com.zl.ai.gladosclaw.knowledge;

import java.util.ArrayList;
import java.util.List;

/** 一次同步检查的结果。只读，不含任何修改动作。 */
public class SyncCheckResult {

    /** 问题类型。 */
    public enum IssueType {
        /** catalog 有登记，向量库里没有对应分段。 */
        MISSING_IN_STORE,
        /** 向量库有数据，catalog 未登记。 */
        ORPHAN_IN_STORE,
        /** 分段数与登记不符。 */
        CHUNK_MISMATCH,
        /** 关键词索引记录数与向量库点数不符。 */
        INDEX_MISMATCH,
        /** 检查过程本身出错。 */
        CHECK_ERROR
    }

    /** 单条问题。 */
    public static class Issue {
        private final IssueType type;
        private final String kbId;
        private final String detail;

        public Issue(IssueType type, String kbId, String detail) {
            this.type = type;
            this.kbId = kbId;
            this.detail = detail;
        }

        public IssueType getType() { return type; }

        public String getKbId() { return kbId; }

        public String getDetail() { return detail; }
    }

    /** 单个知识库的统计。 */
    public static class BaseStat {
        private final String kbId;
        private final long storePoints;
        private final long catalogDocuments;
        private final long indexRecords;

        public BaseStat(String kbId, long storePoints, long catalogDocuments, long indexRecords) {
            this.kbId = kbId;
            this.storePoints = storePoints;
            this.catalogDocuments = catalogDocuments;
            this.indexRecords = indexRecords;
        }

        public String getKbId() { return kbId; }

        public long getStorePoints() { return storePoints; }

        public long getCatalogDocuments() { return catalogDocuments; }

        public long getIndexRecords() { return indexRecords; }
    }

    private final long startedAt;
    private long finishedAt;
    private final List<BaseStat> stats = new ArrayList<>();
    private final List<Issue> issues = new ArrayList<>();

    public SyncCheckResult(long startedAt) {
        this.startedAt = startedAt;
    }

    public long getStartedAt() { return startedAt; }

    public long getFinishedAt() { return finishedAt; }

    public void setFinishedAt(long finishedAt) { this.finishedAt = finishedAt; }

    public List<BaseStat> getStats() { return stats; }

    public List<Issue> getIssues() { return issues; }

    public void addStat(BaseStat stat) { stats.add(stat); }

    public void addIssue(Issue issue) { issues.add(issue); }

    public boolean isHealthy() {
        return issues.stream().noneMatch(i -> i.getType() != IssueType.CHECK_ERROR)
                && issues.stream().noneMatch(i -> i.getType() == IssueType.CHECK_ERROR);
    }

    /** 只统计数据类问题，不含检查错误。 */
    public long dataIssueCount() {
        return issues.stream().filter(i -> i.getType() != IssueType.CHECK_ERROR).count();
    }
}
