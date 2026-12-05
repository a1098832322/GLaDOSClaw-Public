package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.diary.DiaryAccessPolicy;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.util.ActorScopes;

/**
 * 团队模式下的日记访问策略（需求 §13.6 用户隔离）。
 *
 * <p>与 {@code ChatHandler}/{@code SessionsHandler} 复用同一份 {@link TeamSessionStore}
 * 归属数据，但判定比它们更严：</p>
 *
 * <ul>
 *   <li>团队未启用 → {@link DiaryAccessPolicy#ALLOW_ALL}：单用户部署只有一个身份，
 *       保持既有行为不变；</li>
 *   <li>团队启用但 actor 不可解析 → 拒绝一切（fail closed），不得退化成"看得到全部"；</li>
 *   <li>会话没有归属记录 → 拒绝。{@code TeamSessionStore.canView} 对缺失记录返回 true
 *       （用于兼容历史会话的普通会话列表），但日记是"按人隔离"的数据，无归属记录
 *       不能解释为"所有人可见"，因此这里单独收紧，且不修改 {@code TeamSessionStore}
 *       自身的语义，避免影响会话列表与聊天链路。</li>
 * </ul>
 */
public final class TeamDiaryAccessPolicy implements DiaryAccessPolicy {

    private final TeamSessionStore store;
    private final Config config;

    private TeamDiaryAccessPolicy(TeamSessionStore store, Config config) {
        this.store = store;
        this.config = config;
    }

    /**
     * 按当前配置解析策略。
     *
     * @param store 团队会话归属存储；为 null 时说明调用方没有多用户上下文
     */
    public static DiaryAccessPolicy of(Config config, TeamSessionStore store) {
        if (store == null || config == null || !config.getTeam().isEnabled()) {
            return DiaryAccessPolicy.ALLOW_ALL;
        }
        return new TeamDiaryAccessPolicy(store, config);
    }

    @Override
    public boolean enforcesIsolation() {
        return true;
    }

    @Override
    public boolean canView(String sessionKey, String actor) {
        if (sessionKey == null || sessionKey.isBlank()) return false;
        String user = usableActor(actor);
        if (user == null) return false;
        if (store.get(sessionKey) == null) return false;
        return store.canView(sessionKey, user, config.getTeam());
    }

    @Override
    public boolean canWrite(String sessionKey, String actor) {
        if (sessionKey == null || sessionKey.isBlank()) return false;
        String user = usableActor(actor);
        if (user == null) return false;
        if (store.get(sessionKey) == null) return false;
        return store.canWrite(sessionKey, user, config.getTeam());
    }

    /** 归一化后的可用 actor；不可解析时返回 null（调用方据此 fail closed）。 */
    private static String usableActor(String actor) {
        if (ActorScopes.normalize(actor) == null) return null;
        return actor.trim();
    }
}
