package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.security.SecretRedactor;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 对话日记的敏感信息过滤（需求 §13.2）。
 *
 * <p>生成前对输入做一次，生成后对模型输出再做一次——模型可能把输入里的凭据
 * 原样抄回，也可能自行拼出新的凭据形态。凭据主体复用
 * {@link SecretRedactor#redact}（进程内统一的出口脱敏器，占位符稳定且不可逆），
 * 再补充日记特有的形态：私钥块、Cookie、JWT、云厂商密钥与敏感路径。</p>
 */
public final class DiaryRedactor {

    /** 补充脱敏使用的占位符（与 SecretRedactor 的稳定占位符风格一致）。 */
    public static final String MASK = "<redacted:diary>";

    private static final Pattern PRIVATE_KEY_BLOCK = Pattern.compile(
            "-----BEGIN[^-]*PRIVATE KEY-----[\\s\\S]*?-----END[^-]*PRIVATE KEY-----",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern COOKIE = Pattern.compile(
            "(?i)\\b(set-)?cookie\\b\\s*[:=]\\s*[^\\s,;]{4,}");

    private static final Pattern JWT = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}\\b");

    private static final Pattern AWS_SECRET = Pattern.compile(
            "\\b(AKIA|ASIA)[0-9A-Z]{12,}\\b");

    /** 私钥/凭据目录路径：只屏蔽路径本身，保留可读的上下文。 */
    private static final Pattern SENSITIVE_PATH = Pattern.compile(
            "(?i)(\\S*[/\\\\]\\.ssh[/\\\\]\\S*|\\S*[/\\\\]\\.aws[/\\\\]credentials\\S*"
                    + "|\\S*[/\\\\]\\.gnupg[/\\\\]\\S*)");

    private DiaryRedactor() {
    }

    /** 单条文本脱敏；null/空输入原样返回。 */
    public static String redact(String text) {
        if (text == null || text.isBlank()) return text;
        String redacted = SecretRedactor.redact(text);
        redacted = PRIVATE_KEY_BLOCK.matcher(redacted).replaceAll("[私钥内容已脱敏]");
        redacted = COOKIE.matcher(redacted).replaceAll("cookie=" + MASK);
        redacted = JWT.matcher(redacted).replaceAll(MASK);
        redacted = AWS_SECRET.matcher(redacted).replaceAll(MASK);
        redacted = SENSITIVE_PATH.matcher(redacted).replaceAll("[敏感路径已脱敏]");
        return redacted;
    }

    /** 批量脱敏会话消息正文。 */
    public static List<String> redactAll(List<String> texts) {
        List<String> result = new ArrayList<>();
        if (texts == null) return result;
        for (String text : texts) {
            result.add(redact(text));
        }
        return result;
    }

    /**
     * 就地脱敏整篇日记的所有条目与来源标题。
     *
     * @return 是否发生了实际改动（供审计记录使用）
     */
    public static boolean redactDiary(DailyDiary diary) {
        if (diary == null) return false;
        boolean[] changed = {false};
        diary.setTopics(redactItems(diary.getTopics(), changed));
        diary.setDecisions(redactItems(diary.getDecisions(), changed));
        diary.setPreferences(redactItems(diary.getPreferences(), changed));
        diary.setFollowUps(redactItems(diary.getFollowUps(), changed));
        List<DiaryReflection> reflections = new ArrayList<>();
        if (diary.getReflections() != null) {
            for (DiaryReflection reflection : diary.getReflections()) {
                if (reflection == null) continue;
                apply(reflection, changed);
                reflections.add(reflection);
            }
        }
        diary.setReflections(reflections);
        if (diary.getSources() != null) {
            for (DiarySourceSession source : diary.getSources()) {
                if (source == null) continue;
                String title = redact(source.getTitleSnapshot());
                if (title != null && !title.equals(source.getTitleSnapshot())) {
                    source.setTitleSnapshot(title);
                    changed[0] = true;
                }
            }
        }
        return changed[0];
    }

    private static List<DiaryItem> redactItems(List<DiaryItem> items, boolean[] changed) {
        List<DiaryItem> result = new ArrayList<>();
        if (items == null) return result;
        for (DiaryItem item : items) {
            if (item == null) continue;
            apply(item, changed);
            result.add(item);
        }
        return result;
    }

    private static void apply(DiaryItem item, boolean[] changed) {
        String content = redact(item.getContent());
        if (content != null && !content.equals(item.getContent())) {
            item.setContent(content);
            changed[0] = true;
        }
        String title = redact(item.getSourceTitle());
        if (title != null && !title.equals(item.getSourceTitle())) {
            item.setSourceTitle(title);
            changed[0] = true;
        }
    }
}
