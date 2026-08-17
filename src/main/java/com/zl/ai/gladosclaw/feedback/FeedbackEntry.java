package com.zl.ai.gladosclaw.feedback;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 用户反馈条目 */
public class FeedbackEntry {
    private String id = UUID.randomUUID().toString().substring(0, 8);
    private String title;
    private String content;
    private String version;
    private String ip;
    private String reporter;
    private boolean isPublic = true;
    private String status = "open"; // open | replied | completed | deleted
    private long createdAt = System.currentTimeMillis();
    private long updatedAt = System.currentTimeMillis();
    private List<Reply> replies = new ArrayList<>();

    public FeedbackEntry() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public String getIp() { return ip; }
    public void setIp(String ip) { this.ip = ip; }

    public String getReporter() { return reporter; }
    public void setReporter(String reporter) { this.reporter = reporter; }

    public boolean isPublic() { return isPublic; }
    public void setPublic(boolean isPublic) { this.isPublic = isPublic; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public long getCreatedAt() { return createdAt; }
    public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }

    public long getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }

    public List<Reply> getReplies() { return replies; }
    public void setReplies(List<Reply> replies) { this.replies = replies != null ? replies : new ArrayList<>(); }

    public static class Reply {
        private String author;
        private String content;
        private long createdAt = System.currentTimeMillis();

        public Reply() {}
        public Reply(String author, String content) { this.author = author; this.content = content; }

        public String getAuthor() { return author; }
        public void setAuthor(String author) { this.author = author; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public long getCreatedAt() { return createdAt; }
        public void setCreatedAt(long createdAt) { this.createdAt = createdAt; }
    }
}
