package com.zl.ai.gladosclaw.security;

import java.util.Set;

/**
 * 管理面作用域闭集（FR-TM-R02 / FR-CH-R04）。
 *
 * <p>所有 REST、CLI 远程操作和 Web 控件使用同一组判断；角色 scopes 中
 * 未列出的 scope 一律拒绝（保守默认）。</p>
 */
public final class OperatorScopes {

    /** 只读管理操作：列表、详情、审计。 */
    public static final String READ = "operator.read";
    /** 通用写操作：配置、会话内容等。 */
    public static final String WRITE = "operator.write";
    /** 配对/审批类操作。 */
    public static final String APPROVALS = "operator.approvals";
    /** 全局审批审计查询；与处理审批的 scope 分离。 */
    public static final String AUDIT = "operator.audit";
    /** 渠道创建、更新、启停。 */
    public static final String CHANNELS = "operator.channels";
    /** Irreversible or recovery-sensitive administrative operations. */
    public static final String ADMIN = "operator.admin";

    public static final Set<String> ALL = Set.of(READ, WRITE, APPROVALS, AUDIT, CHANNELS, ADMIN);

    private OperatorScopes() {}

    /** 是否为已知 scope。 */
    public static boolean isKnown(String scope) {
        return scope != null && ALL.contains(scope);
    }
}
