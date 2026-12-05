package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Git 协作署名（FR-TM-R07，可选开关，默认关闭）。
 *
 * <p>共享会话（prompters 多于一人）通过 exec 运行 {@code git commit} 时，
 * 按实际参与人追加去重后的 {@code Co-authored-by} trailer。</p>
 *
 * <p>硬性约束：</p>
 * <ul>
 *   <li>不得伪造未知邮箱：仅当用户名本身是邮箱，或配置了
 *       {@code coAuthor.emailDomain} 时才生成 {@code user@domain}；
 *       无法确定邮箱的参与者直接跳过；</li>
 *   <li>关闭开关时保持现有 Git 行为（不做任何注入）；</li>
 *   <li>PR 回链仅输出会话 key，不含认证信息或私密正文。</li>
 * </ul>
 */
@RequiredArgsConstructor
public final class TeamCoAuthorService {

    private static volatile TeamCoAuthorService active;

    private final Config config;
    private final TeamSessionStore teamSessionStore;

    /** Gateway 启动时激活（供工具链静态访问，避免深层构造器布线）。 */
    public static void activate(TeamCoAuthorService service) {
        active = service;
    }

    /** 当前激活实例；未激活（单用户模式/未接线）时返回 null。 */
    public static TeamCoAuthorService active() {
        return active;
    }

    private boolean enabled() {
        TeamConfig team = config.getTeam();
        return team != null && team.isEnabled() && team.getCoAuthor() != null && team.getCoAuthor().isEnabled();
    }

    /** 会话的实际参与人（prompters，去重保序）。 */
    public List<String> participants(String sessionKey) {
        if (teamSessionStore == null) return List.of();
        TeamSessionStore.Ownership ownership = teamSessionStore.get(sessionKey);
        if (ownership == null || ownership.prompters == null) return List.of();
        return new ArrayList<>(new LinkedHashSet<>(ownership.prompters));
    }

    /** 共享会话判定：实际参与人多于一人。 */
    public boolean isSharedSession(String sessionKey) {
        return participants(sessionKey).size() > 1;
    }

    /**
     * 生成 Co-authored-by trailer 行（去重、跳过无法确定邮箱的参与人）。
     * 会话 owner 视为提交主作者，只署其余参与人。
     */
    public List<String> trailersFor(String sessionKey) {
        List<String> trailers = new ArrayList<>();
        if (!enabled() || !isSharedSession(sessionKey)) return trailers;
        TeamSessionStore.Ownership ownership = teamSessionStore.get(sessionKey);
        String primary = ownership == null ? null : ownership.owner;
        String domain = emailDomain();
        Set<String> seen = new LinkedHashSet<>();
        for (String participant : participants(sessionKey)) {
            if (participant == null || participant.isBlank()) continue;
            if (participant.equals(primary)) continue; // 主作者不署 co-author
            String email = emailFor(participant, domain);
            if (email == null) continue; // 未知邮箱：跳过，绝不伪造
            if (!seen.add(email)) continue; // 去重
            trailers.add("Co-authored-by: " + displayName(participant) + " <" + email + ">");
        }
        return trailers;
    }

    /** PR 回链页脚（不含认证信息或私密正文）。 */
    public String sessionLink(String sessionKey) {
        return "Session: " + sessionKey;
    }

    /**
     * FR-TM-R07 注入点：开关开启且共享会话时，为 git commit 命令追加 trailer。
     * 非 git commit、已含署名、非共享会话时返回 null（调用方沿用原命令）。
     */
    public String injectIntoGitCommit(String sessionKey, String command) {
        if (!enabled() || command == null) return null;
        String trimmed = command.trim();
        if (!trimmed.startsWith("git commit")) return null;
        if (trimmed.contains("Co-authored-by:")) return null; // 已有署名，不重复
        List<String> trailers = trailersFor(sessionKey);
        if (trailers.isEmpty()) return null;
        StringBuilder builder = new StringBuilder(trimmed);
        for (String trailer : trailers) {
            builder.append(" --trailer \"").append(trailer.replace("\"", "\\\"")).append("\"");
        }
        return builder.toString();
    }

    private String emailDomain() {
        TeamConfig.CoAuthor coAuthor = config.getTeam().getCoAuthor();
        return coAuthor == null || coAuthor.getEmailDomain() == null ? "" : coAuthor.getEmailDomain().trim();
    }

    private static String emailFor(String username, String domain) {
        if (username.contains("@")) return username; // 用户名本身是邮箱
        if (!domain.isBlank()) return username + "@" + domain;
        return null; // 无法确定邮箱 → 跳过（不伪造）
    }

    private static String displayName(String username) {
        int at = username.indexOf('@');
        return at > 0 ? username.substring(0, at) : username;
    }
}
