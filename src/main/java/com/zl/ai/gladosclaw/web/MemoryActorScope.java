package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.util.ActorScopes;

import java.util.List;
import java.util.function.Predicate;

/**
 * 记忆 API 的按 actor 隔离范围（需求 §6.4 / §8.4 / §13.6）。
 *
 * <p>与日记隔离（{@link TeamDiaryAccessPolicy}）共用同一份团队归属数据，但记忆条目
 * 没有逐条 owner 记录，可见性按以下顺序判定（每一步都 fail closed）：</p>
 *
 * <ol>
 *   <li>团队未启用 → 不隔离，行为与单用户部署完全一致；</li>
 *   <li>启用但 actor 不可解析 → {@link #failClosed()}，调用方必须整体拒绝（403），
 *       绝不退化成"看得到全部"；</li>
 *   <li>条目带显式 {@code actor} 标记 → 只有本人可见；</li>
 *   <li>条目带 {@code session_key:} 标签 → 按团队会话归属判定，任一来源会话不可见
 *       即整条不可见（合并条目按来源污染传播）；</li>
 *   <li>无归属条目（历史数据或 agent 级共享记忆）→ 仅对可查看他人会话的角色可见，
 *       隔离角色一律不可见。</li>
 * </ol>
 */
public final class MemoryActorScope {

    private final TeamConfig team;
    private final com.zl.ai.gladosclaw.memory.diary.DiaryAccessPolicy policy;
    private final String actor;
    private final boolean enforced;

    private MemoryActorScope(TeamConfig team,
                             com.zl.ai.gladosclaw.memory.diary.DiaryAccessPolicy policy,
                             String actor, boolean enforced) {
        this.team = team;
        this.policy = policy;
        this.actor = actor;
        this.enforced = enforced;
    }

    /**
     * 解析当前请求的记忆隔离范围。
     *
     * @param rawActor 当前请求身份；团队未启用时忽略，启用时不可解析即 fail closed
     */
    public static MemoryActorScope of(Config config, TeamSessionStore store, String rawActor) {
        var policy = TeamDiaryAccessPolicy.of(config, store);
        if (!policy.enforcesIsolation()) {
            return new MemoryActorScope(null, policy, null, false);
        }
        String actor = ActorScopes.normalize(rawActor) == null ? null : rawActor.trim();
        return new MemoryActorScope(config == null ? null : config.getTeam(), policy, actor, true);
    }

    /** 团队隔离是否生效（未生效时所有判定都放行，保持单用户行为不变）。 */
    public boolean enforced() {
        return enforced;
    }

    /** 隔离生效但身份不可解析：调用方必须整体拒绝，不得按"无过滤"处理。 */
    public boolean failClosed() {
        return enforced && actor == null;
    }

    /** 当前请求 actor；隔离未生效时为 {@code null}。 */
    public String actor() {
        return actor;
    }

    /** 当前用户是否可以看到某个来源会话（日记/记忆共用同一套会话归属判定）。 */
    public boolean canSeeSession(String sessionKey) {
        if (!enforced) return true;
        return actor != null && policy.canView(sessionKey, actor);
    }

    /**
     * 当前用户是否可以看到无归属的共享条目（历史数据 / agent 级记忆）。
     *
     * <p>判定复用团队角色的 {@code sessionsOthers} 语义：能查看他人会话的角色
     * （view/write）可以管理共享记忆；隔离角色一律不可见（fail closed）。</p>
     */
    public boolean canSeeShared() {
        if (!enforced) return true;
        return "view".equals(roleSessionsOthers()) || "write".equals(roleSessionsOthers());
    }

    /** 当前用户是否可以执行影响全局共享状态的操作（批量晋升、回填、档位切换等）。 */
    public boolean canModifyShared() {
        if (!enforced) return true;
        return "write".equals(roleSessionsOthers());
    }

    private String roleSessionsOthers() {
        if (team == null || actor == null) return "none";
        TeamConfig.TeamRole role = team.roleFor(actor);
        return role == null || role.getSessionsOthers() == null
                ? "none" : role.getSessionsOthers();
    }

    /** 条目对当前用户是否可见（需求 §8.4：列表、计数、来源与决策不得跨用户暴露）。 */
    public boolean canSee(MemoryEntry entry) {
        if (!enforced) return true;
        if (entry == null) return false;
        if (entry.getActor() != null && !entry.getActor().isBlank()) {
            if (actor != null && actor.equals(entry.getActor().trim())) return true;
            // 显式归属他人：不直接拒绝，回落到角色判定——可查看他人会话的角色
            // （owner/write）仍然可管理；隔离角色不可见（fail closed）。
            return canSeeShared();
        }
        List<String> sessionKeys = entrySessions(entry);
        if (sessionKeys.isEmpty()) return canSeeShared();
        // 任一来源会话不可见即整条不可见，避免通过合并条目拼出他人内容
        for (String key : sessionKeys) {
            if (!canSeeSession(key)) return false;
        }
        return true;
    }

    /** 返回一个与当前范围一致的条目可见性谓词。 */
    public Predicate<MemoryEntry> visibility() {
        return this::canSee;
    }

    /** 提取条目标签里的来源会话 key（{@code session_key:} 前缀）。 */
    static List<String> entrySessions(MemoryEntry entry) {
        if (entry.getTags() == null) return List.of();
        return entry.getTags().stream()
                .filter(tag -> tag != null && tag.startsWith("session_key:"))
                .map(tag -> tag.substring("session_key:".length()))
                .filter(key -> !key.isBlank())
                .toList();
    }
}
