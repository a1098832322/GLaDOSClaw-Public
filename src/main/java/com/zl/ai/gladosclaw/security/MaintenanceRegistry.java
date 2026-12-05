package com.zl.ai.gladosclaw.security;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 系统维护范围注册表（DR-11）。
 *
 * <p>两条索引：</p>
 * <ul>
 *   <li>{@code taskName → scope}：服务端在启动时登记的维护任务类型（如 heartbeat），
 *       供 ProviderManager 在创建维护执行时解析范围；</li>
 *   <li>{@code rootExecutionId → scope}：每次维护执行开始时由服务端生成的唯一
 *       rootExecutionId 绑定范围，供审批服务在工具请求时判定是否属于维护任务。
 *       该 id 由服务端生成，请求体/sessionKey 无法伪造，因此伪造系统身份不生效。</li>
 * </ul>
 */
public final class MaintenanceRegistry {

    private final ConcurrentHashMap<String, MaintenanceScope> tasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, MaintenanceScope> roots = new ConcurrentHashMap<>();

    /** 登记/覆盖一个命名维护任务的范围。 */
    public void registerTask(String taskName, MaintenanceScope scope) {
        if (taskName == null || taskName.isBlank() || scope == null) return;
        tasks.put(taskName, scope);
    }

    public MaintenanceScope scopeForTask(String taskName) {
        return taskName == null ? null : tasks.get(taskName);
    }

    /** 为一次具体维护执行绑定 rootExecutionId。 */
    public void registerRoot(String rootExecutionId, MaintenanceScope scope) {
        if (rootExecutionId == null || rootExecutionId.isBlank() || scope == null) return;
        roots.put(rootExecutionId, scope);
    }

    /** 解除绑定（维护执行结束时调用）。 */
    public void unregisterRoot(String rootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return;
        roots.remove(rootExecutionId);
    }

    /** 查询某次执行是否属于维护任务及其范围。 */
    public MaintenanceScope lookupRoot(String rootExecutionId) {
        return rootExecutionId == null || rootExecutionId.isBlank() ? null : roots.get(rootExecutionId);
    }
}
