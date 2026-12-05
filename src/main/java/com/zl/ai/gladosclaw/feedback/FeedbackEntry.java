package com.zl.ai.gladosclaw.feedback;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 用户反馈条目 */
public class FeedbackEntry {
    @Getter
    @Setter
    private String id = UUID.randomUUID().toString().substring(0, 8);
    @Getter
    @Setter
    private String title;
    @Getter
    @Setter
    private String content;
    @Getter
    @Setter
    private String version;
    @Getter
    @Setter
    private String ip;
    @Getter
    @Setter
    private String reporter;
    private boolean isPublic = true;
    @Getter
    @Setter
    private String status = "open"; // open | replied | completed | deleted
    @Getter
    @Setter
    private long createdAt = System.currentTimeMillis();
    @Getter
    @Setter
    private long updatedAt = System.currentTimeMillis();
    @Getter
    private List<Reply> replies = new ArrayList<>();

    public FeedbackEntry() {}

    public boolean isPublic() { return isPublic; }
    public void setPublic(boolean isPublic) { this.isPublic = isPublic; }

    public void setReplies(List<Reply> replies) { this.replies = replies != null ? replies : new ArrayList<>(); }

    @Getter
    @Setter
    public static class Reply {
        private String author;
        private String content;
        private long createdAt = System.currentTimeMillis();

        public Reply() {}
        public Reply(String author, String content) { this.author = author; this.content = content; }

    }
}
