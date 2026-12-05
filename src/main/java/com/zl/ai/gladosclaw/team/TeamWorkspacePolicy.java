package com.zl.ai.gladosclaw.team;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

/**
 * 团队工作区策略（FR-TM-R06）。
 *
 * <p>guest（角色 {@code sandbox=required}，默认 guest 角色即如此）使用私有可写工作区，
 * 不读写共享 Agent 工作区；强隔离（Docker 沙箱）尚未实现，因此本策略在应用层
 * <b>fail-closed</b>：显式阻止高风险工具，绝不伪装成已隔离。</p>
 *
 * <p>未知用户或团队启用但角色缺失一律按最保守策略处理。</p>
 */
public final class TeamWorkspacePolicy {

    /** 应用层可强制阻断的高风险工具（进程执行与共享工作区写入）。 */
    private static final Set<String> GUEST_DENIED_TOOLS =
            Set.of("exec", "write_file", "edit_file", "apply_patch", "process");

    /** 私有工作区相对根目录。 */
    private static final String GUEST_ROOT = "guests";

    public static final String LIMITATION_NOTICE =
            "guest 会话使用私有工作区；Docker 强隔离未实现前，进程执行与共享工作区写入工具已被禁止。";

    public record Policy(boolean allowSharedWorkspace, String privateWorkspace,
                         Set<String> deniedTools, String limitationNotice) {
        public boolean restricted() {
            return !allowSharedWorkspace;
        }
    }

    private TeamWorkspacePolicy() {}

    /**
     * 解析某用户的默认工作区策略。
     * 团队未启用 → 不受限（单用户模式行为不变）。
     */
    public static Policy resolve(Config config, String username) {
        TeamConfig team = config == null ? null : config.getTeam();
        if (team == null || !team.isEnabled()) {
            return new Policy(true, "", Set.of(), "");
        }
        if (username == null || username.isBlank()) {
            return restricted(config, "anonymous");
        }
        TeamConfig.TeamUser user = team.getUser(username);
        if (user == null || !user.isEnabled()) {
            return restricted(config, username);
        }
        TeamConfig.TeamRole role = team.roleFor(username);
        if (role == null) {
            return restricted(config, username);
        }
        if ("required".equalsIgnoreCase(role.getSandbox())) {
            return restricted(config, username);
        }
        return new Policy(true, "", Set.of(), "");
    }

    private static Policy restricted(Config config, String username) {
        String workspaceRoot = config.getWorkspacePath();
        String privateWorkspace = Paths.get(workspaceRoot, GUEST_ROOT, safeSegment(username)).toString();
        return new Policy(false, privateWorkspace, GUEST_DENIED_TOOLS, LIMITATION_NOTICE);
    }

    /**
     * 用户名安全化：只保留安全字符，杜绝路径穿越（../、绝对路径、分隔符）。
     */
    static String safeSegment(String username) {
        if (username == null || username.isBlank()) return "anonymous";
        String safe = username.replaceAll("[^A-Za-z0-9._@-]", "_");
        // 去掉可能形成穿越的片段
        safe = safe.replace("..", "_");
        if (safe.isBlank() || ".".equals(safe)) return "anonymous";
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    /** 创建私有工作区目录（幂等）。 */
    public static Path ensurePrivateWorkspace(String privateWorkspace) throws IOException {
        Path path = Paths.get(privateWorkspace).toAbsolutePath().normalize();
        Files.createDirectories(path);
        return path;
    }

    /**
     * 子会话继承：父会话策略直接复用（child 执行上下文复制 toolInvocationPolicy），
     * 该方法用于显式声明继承语义并便于测试。
     */
    public static Policy inherit(Policy parent) {
        return parent == null ? new Policy(true, "", Set.of(), "") : parent;
    }
}
