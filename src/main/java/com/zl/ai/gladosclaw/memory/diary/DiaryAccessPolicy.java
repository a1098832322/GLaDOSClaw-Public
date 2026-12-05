package com.zl.ai.gladosclaw.memory.diary;

/**
 * 对话日记的会话访问策略（需求 §13.6 用户隔离）。
 *
 * <p>日记的来源收集、来源可用性判定与排除/恢复操作都必须经过同一个策略：来源会话
 * "存在"不等于"当前用户有权查看"，会话键前缀也不能当授权依据。把判定收敛到一处，
 * 避免出现"日记排除了某个会话、来源列表却仍然列出"这类不一致。</p>
 *
 * <p>{@link #enforcesIsolation()} 决定持久化作用域：启用隔离时日记索引、排除列表与
 * DREAMS.md 日记分区按 actor 分开存放/标记；未启用时沿用工作空间共享的单份存储，
 * 与历史行为保持一致。</p>
 */
public interface DiaryAccessPolicy {

    /** 是否启用用户级隔离（团队模式）。 */
    boolean enforcesIsolation();

    /** 当前 actor 是否可以查看该会话（用于来源收集、来源可用性与日记读取）。 */
    boolean canView(String sessionKey, String actor);

    /** 当前 actor 是否可以修改该会话的日记排除状态。 */
    boolean canWrite(String sessionKey, String actor);

    /**
     * 不启用隔离的策略：单用户部署与单元测试使用。
     *
     * <p>它不是"宽松的授权"，而是"根本没有多用户上下文"：此时只有一个身份，
     * 会话可见性由既有的会话列表接口决定。</p>
     */
    DiaryAccessPolicy ALLOW_ALL = new DiaryAccessPolicy() {
        @Override
        public boolean enforcesIsolation() {
            return false;
        }

        @Override
        public boolean canView(String sessionKey, String actor) {
            return true;
        }

        @Override
        public boolean canWrite(String sessionKey, String actor) {
            return true;
        }
    };

    /**
     * 拒绝一切的策略：actor 身份缺失且需要隔离时使用（fail closed）。
     *
     * <p>身份不可用时绝不能退化成"看得到全部"，否则团队模式下未认证请求就能读到
     * 所有用户的日记。</p>
     */
    DiaryAccessPolicy DENY_ALL = new DiaryAccessPolicy() {
        @Override
        public boolean enforcesIsolation() {
            return true;
        }

        @Override
        public boolean canView(String sessionKey, String actor) {
            return false;
        }

        @Override
        public boolean canWrite(String sessionKey, String actor) {
            return false;
        }
    };
}
