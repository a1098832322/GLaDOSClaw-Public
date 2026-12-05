package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 安全守卫 - 工作空间沙箱和命令黑名单
 * 
 * 提供两个主要的安全特性：
 * 1. 工作空间沙箱：限制文件操作在工作空间目录内
 * 2. 命令黑名单：阻止危险的 shell 命令
 * 
 * 使用示例：
 *   SecurityGuard guard = new SecurityGuard(workspace, true);
 *   String error = guard.checkFilePath(filePath);
 *   if (error != null) {
 *       throw new SecurityException(error);
 *   }
 */
public class SecurityGuard {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security");

    @Getter
    private final String workspace;
    @Getter
    private volatile SandboxMode sandboxMode;
    @Getter
    private volatile boolean allowWorkspaceOutsideAccess;
    @Getter
    private volatile AgentSecurityConfig.ApplicationFallback applicationFallback;
    @Getter
    private volatile AgentSecurityConfig.SandboxBackend sandboxBackend = AgentSecurityConfig.SandboxBackend.AUTO;
    /** v3 policy snapshot used by the unified decision engine. */
    private volatile AgentSecurityConfig securityConfig = new AgentSecurityConfig();
    @Getter
    private volatile AgentSecurityConfig.ApprovalMode approvalMode = AgentSecurityConfig.ApprovalMode.AUTO;
    /** 规则列表是否成功加载；null 表示加载故障（保守拒绝），不再承载旧黑名单语义。 */
    private volatile List<Pattern> commandRules;
    private final List<Path> protectedPaths;

    /**
     * 构造函数 - 仅按工作空间范围创建（不携带任何命令规则；规则由统一策略消费）。
     */
    public SecurityGuard(String workspace, boolean restrictToWorkspace) {
        this(workspace, restrictToWorkspace, null);
    }

    /** 兼容旧签名：{@code customBlacklist} 不再生效，命令风险由可见规则处理（§3.2）。 */
    public SecurityGuard(String workspace, boolean restrictToWorkspace, List<String> customBlacklist) {
        this.workspace = normalizeWorkspacePath(workspace);
        this.sandboxMode = restrictToWorkspace ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
        this.allowWorkspaceOutsideAccess = !restrictToWorkspace;
        this.applicationFallback = AgentSecurityConfig.ApplicationFallback.APPLICATION_INTERCEPT;
        this.commandRules = new ArrayList<>();
        this.protectedPaths = buildDefaultProtectedPaths();
        logger.info("SecurityGuard initialized", Map.of(
            "workspace", this.workspace,
            "sandboxMode", this.sandboxMode,
            "protectedPaths", protectedPaths.size()
        ));
    }

    /** 兼容旧签名；v3 中不再有独立的黑名单开关。 */
    public SecurityGuard(String workspace, boolean restrictToWorkspace,
                        List<String> customBlacklist, boolean ignoredBlacklistEnabled) {
        this(workspace, restrictToWorkspace, customBlacklist);
    }

    /** Creates a guard from the unified environment security configuration. */
    public SecurityGuard(String workspace, AgentSecurityConfig securityConfig) {
        this.workspace = normalizeWorkspacePath(workspace);
        if (securityConfig != null) {
            this.securityConfig = securityConfig;
            this.allowWorkspaceOutsideAccess =
                    securityConfig.getFileAccess() == AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE;
            this.approvalMode = securityConfig.getApprovalMode();
            this.sandboxMode = securityConfig.getEffectiveSandboxMode();
            this.sandboxBackend = securityConfig.getSandboxBackend();
            this.applicationFallback = securityConfig.getApplicationFallback();
        } else {
            this.sandboxMode = SandboxMode.WORKSPACE_WRITE;
            this.applicationFallback = AgentSecurityConfig.ApplicationFallback.APPLICATION_INTERCEPT;
        }
        this.commandRules = new ArrayList<>();
        this.protectedPaths = buildDefaultProtectedPaths();
        logger.info("SecurityGuard initialized", Map.of(
            "workspace", this.workspace,
            "sandboxMode", this.sandboxMode,
            "approvalMode", this.approvalMode.name(),
            "protectedPaths", protectedPaths.size()
        ));
    }

    /**
     * 检查文件路径是否允许访问
     * 
     * 使用 toRealPath() 解析符号链接，防止通过符号链接绕过工作空间沙箱。
     * 对于尚不存在的路径，回退到对父目录进行 toRealPath() 检查。
     * 
     * @param filePath 待检查的文件路径
     * @return 如果被阻止则返回错误消息，允许则返回 null
     */
    public String checkFilePath(String filePath) {
        if (filePath == null || filePath.isEmpty()) {
            return "File path is required";
        }

        try {
            Path resolvedPath = resolveRealPath(Paths.get(filePath));

            // 始终检查受保护文件（无论是否启用 workspace 限制）
            String protectedError = checkProtectedPath(resolvedPath, filePath);
            if (protectedError != null) {
                return protectedError;
            }

            if (!isRestrictToWorkspace()) {
                return null; // 无 workspace 限制，且不是受保护文件，放行
            }

            Path workspacePath = resolveRealPath(Paths.get(workspace));

            // 检查路径是否在工作空间内
            if (!resolvedPath.startsWith(workspacePath)) {
                logger.warn("File path blocked (outside workspace)", Map.of(
                    "path", filePath,
                    "resolved", resolvedPath.toString(),
                    "workspace", workspace
                ));
                return String.format(
                    "Access denied: Path '%s' is outside workspace '%s'",
                    filePath, workspace
                );
            }

            return null; // 允许访问

        } catch (Exception e) {
            logger.error("Error checking file path", Map.of("path", filePath, "error", e.getMessage()));
            return "Invalid file path: " + e.getMessage();
        }
    }

    /** Checks an isolated task worktree without mutating the shared guard workspace. */
    public String checkFilePathWithinWorkspace(String filePath, String allowedWorkspace) {
        if (filePath == null || filePath.isBlank() || allowedWorkspace == null || allowedWorkspace.isBlank()) {
            return "File path and isolated workspace are required";
        }
        try {
            Path resolved = resolveRealPath(Paths.get(filePath));
            String protectedError = checkProtectedPath(resolved, filePath);
            if (protectedError != null) return protectedError;
            Path root = resolveRealPath(Paths.get(allowedWorkspace));
            return resolved.startsWith(root) ? null
                    : "Access denied: Path is outside the task workspace";
        } catch (Exception e) {
            return "Invalid file path: " + e.getMessage();
        }
    }

    /** Checks a path that will be written inside an isolated task workspace. */
    public String checkWritePathWithinWorkspace(String filePath, String allowedWorkspace) {
        return checkFilePathWithinWorkspace(filePath, allowedWorkspace);
    }

    /**
     * 解析路径的真实绝对路径，解析所有符号链接。
     * 
     * 如果路径存在，使用 toRealPath() 解析符号链接。
     * 如果路径不存在（如即将创建的文件），递归向上查找存在的父目录并解析，
     * 然后拼接剩余的路径部分，防止通过在已有目录上创建符号链接来绕过沙箱。
     * 
     * @param path 待解析的路径
     * @return 解析后的真实绝对路径
     * @throws IOException 如果路径解析失败
     */
    /** Package-visible so {@link FileOperationApproval} can resolve candidates with the same semantics. */
    static Path resolveRealPath(Path path) throws IOException {
        Path absolutePath = path.toAbsolutePath();

        // 路径存在时直接解析符号链接
        if (absolutePath.toFile().exists()) {
            return absolutePath.toRealPath();
        }

        // 路径不存在时，向上查找存在的祖先目录并解析
        Path current = absolutePath;
        List<String> pendingParts = new ArrayList<>();

        while (current != null && !current.toFile().exists()) {
            pendingParts.add(0, current.getFileName().toString());
            current = current.getParent();
        }

        if (current == null) {
            // 没有任何祖先目录存在，回退到 normalize
            return absolutePath.normalize();
        }

        // 解析存在的祖先目录的真实路径，然后拼接剩余部分
        Path realAncestor = current.toRealPath();
        Path result = realAncestor;
        for (String part : pendingParts) {
            result = result.resolve(part);
        }
        return result.normalize();
    }

    /**
     * Command policy check.
     *
     * <p>v3：旧黑名单硬拒绝（含解释器内联执行、磁盘操作、内核模块等
     * "任何模式都无法通过"的兜底）已下线（§3.2）。命令风险统一由可见的
     * 命令审批规则（{@link CommandRuleMatcher}）与三模式决策
     * （{@link ApprovalPolicyEngine}）处理。这里只保留一个真实的兜底：
     * 用户的规则列表本身加载失败时不放行，而不是用隐藏的同类规则补回。</p>
     *
     * @param command 待检查的 shell 命令
     * @return 如果被阻止则返回错误消息，允许则返回 null
     */
    public String checkCommand(String command) {
        if (command == null || command.isEmpty()) {
            return "Command is required";
        }
        // 规则列表不可用时保守拒绝；这是加载故障，不是隐藏黑名单。
        if (commandRules == null) {
            return "Command blocked: 命令审批规则未成功加载，请检查安全配置";
        }
        return null;
    }

    /**
     * 判断命令是否在 workspace 目录内执行。
     * 
     * 检测两种情况：
     * 1. 命令以 "cd <workspace路径>" 开头，说明显式切换到 workspace 下的子目录
     * 2. 命令中出现的所有绝对路径都在 workspace 内
     * 
     * 只要满足其一，即认为命令在 workspace 内执行。
     */
    private boolean isCommandWithinWorkspace(String command) {
        return commandStaysWithinWorkspace(command);
    }

    /**
     * True when every literal absolute path in the command stays inside the workspace.
     *
     * <p>§6.3：仅校验 working_dir 不足以证明命令不会访问目录外。这里解析命令中出现的
     * 绝对路径（含 {@code cd} 目标），任一路径越界或无法解析即返回 false，
     * 由决策层按需给出 SCOPE_UNVERIFIABLE / 路径例外。</p>
     */
    public boolean commandStaysWithinWorkspace(String command) {
        return commandStaysWithinWorkspace(command, null);
    }

    /**
     * 同 {@link #commandStaysWithinWorkspace(String)}，但同时认默认工作空间与会话当前
     * 选择的工作空间（desktop 允许会话中途切换工作区，见 {@link WorkspaceScope}）。
     */
    public boolean commandStaysWithinWorkspace(String command, String sessionWorkspace) {
        if (workspace == null || workspace.isEmpty()) return false;
        if (command == null || command.isBlank()) return true;
        try {
            for (String candidate : absolutePathsIn(command)) {
                try {
                    Path resolved = resolveRealPath(Paths.get(candidate));
                    if (!WorkspaceScope.withinAnyRoot(workspace, sessionWorkspace, resolved)) return false;
                } catch (Exception unresolvable) {
                    // 无法解析的路径不能证明在范围内，保守返回 false。
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            logger.warn("Failed to check command workspace scope", Map.of(
                "command", command,
                "error", e.getMessage()
            ));
            return false;
        }
    }

    /**
     * Whether the platform can prove the command's path effects stay in scope.
     *
     * <p>§6.3：没有可用的系统沙箱时，只有"静态可界定"的命令才能声称范围受控。
     * 解释器、构建工具、脚本文件和未知程序都可能执行任意代码并访问任意路径，
     * 因此返回 false，由决策层给出 SCOPE_UNVERIFIABLE，而不是伪报隔离有效。</p>
     */
    public boolean canConstrainCommandScope(String command, String cwd) {
        return canConstrainCommandScope(command, cwd, null);
    }

    /** 同 {@link #canConstrainCommandScope(String, String)}，额外认会话当前工作空间。 */
    public boolean canConstrainCommandScope(String command, String cwd, String sessionWorkspace) {
        if (command == null || command.isBlank()) return false;
        if (!commandStaysWithinWorkspace(command, sessionWorkspace)) return false;
        if (cwd != null && !cwd.isBlank() && isPathOutsideWorkspace(cwd, sessionWorkspace)) return false;
        if (containsOpaqueExpansion(command)) return false;
        for (ShellCommandParser.Segment segment : ShellCommandParser.segments(command)) {
            String executable = segment.executable();
            if (executable.isEmpty()) return false;
            if (SCRIPT_CAPABLE_EXECUTABLES.contains(executable)) return false;
            // 脚本文件（.sh/.py/.js 等）本身就是不可静态界定的程序。
            if (executable.matches(".*\\.(sh|bash|zsh|py|js|mjs|cjs|ts|rb|pl|php|ps1|bat|cmd)$")) return false;
        }
        return true;
    }

    /** Programs that can execute arbitrary code supplied at run time. */
    private static final java.util.Set<String> SCRIPT_CAPABLE_EXECUTABLES = java.util.Set.of(
            "sh", "bash", "zsh", "ksh", "dash", "fish", "cmd", "cmd.exe", "powershell",
            "powershell.exe", "pwsh", "python", "python2", "python3", "py", "node", "nodejs",
            "perl", "ruby", "php", "lua", "osascript", "env", "xargs", "eval", "source",
            "mvn", "gradle", "make", "npm", "pnpm", "yarn", "pip", "uv", "go", "cargo",
            "java", "javac", "dotnet", "docker", "kubectl", "ssh", "scp", "rsync", "curl",
            "wget", "nc", "ncat", "tar", "unzip", "find", "sed", "awk");

    private static boolean containsOpaqueExpansion(String command) {
        return command.contains("$(") || command.contains("`") || command.contains("${")
                || command.contains("<(") || command.contains(">(");
    }

    /** Literal absolute paths (POSIX and Windows drive/UNC) appearing in a command. */
    private static List<String> absolutePathsIn(String command) {
        List<String> found = new ArrayList<>();
        for (ShellCommandParser.Segment segment : ShellCommandParser.segments(command)) {
            List<String> argv = segment.argv();
            for (int i = 0; i < argv.size(); i++) {
                String value = ShellCommandParser.stripQuotes(argv.get(i));
                if (value.isEmpty()) continue;
                boolean cdTarget = i > 0 && "cd".equals(ShellCommandParser.stripQuotes(argv.get(i - 1)));
                if (cdTarget || looksAbsolute(value)) {
                    String candidate = value.startsWith("~")
                            ? System.getProperty("user.home") + value.substring(1) : value;
                    if (!candidate.startsWith("-")) found.add(candidate);
                }
            }
        }
        return found;
    }

    private static boolean looksAbsolute(String value) {
        if (value.startsWith("/")) return true;
        if (value.matches("^[A-Za-z]:[\\\\/].*")) return true;   // Windows drive
        if (value.startsWith("\\\\")) return true;               // UNC
        return value.startsWith("~");
    }

    /**
     * 检查工作目录是否允许执行命令
     * 
     * @param workingDir 工作目录路径
     * @return 如果被阻止则返回错误消息，允许则返回 null
     */
    public String checkWorkingDir(String workingDir) {
        if (!isRestrictToWorkspace()) {
            return null; // 无限制
        }

        if (workingDir == null || workingDir.isEmpty()) {
            return null; // 将使用默认工作空间
        }

        return checkFilePath(workingDir);
    }

    /**
     * 检查是否启用了工作空间限制
     */
    public boolean isRestrictToWorkspace() {
        return !allowWorkspaceOutsideAccess && sandboxMode != SandboxMode.DANGER_FULL_ACCESS;
    }

    public void setRestrictToWorkspace(boolean restrictToWorkspace) {
        setAllowWorkspaceOutsideAccess(!restrictToWorkspace);
        setSandboxMode(restrictToWorkspace ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS);
        logger.info("SecurityGuard workspace restriction updated", Map.of(
            "restrictToWorkspace", restrictToWorkspace
        ));
    }

    public void setSandboxMode(SandboxMode sandboxMode) {
        this.sandboxMode = sandboxMode == SandboxMode.READ_ONLY
                ? SandboxMode.WORKSPACE_WRITE
                : (sandboxMode == null ? SandboxMode.WORKSPACE_WRITE : sandboxMode);
        logger.info("SecurityGuard sandbox mode updated", Map.of("sandboxMode", this.sandboxMode));
    }

    public void setAllowWorkspaceOutsideAccess(boolean value) {
        this.allowWorkspaceOutsideAccess = value;
        if (value) this.sandboxMode = SandboxMode.DANGER_FULL_ACCESS;
        else if (this.sandboxMode == SandboxMode.DANGER_FULL_ACCESS) this.sandboxMode = SandboxMode.WORKSPACE_WRITE;
        logger.info("SecurityGuard outside-workspace access updated",
                Map.of("allowWorkspaceOutsideAccess", value));
    }

    public void setApplicationFallback(AgentSecurityConfig.ApplicationFallback fallback) {
        this.applicationFallback = fallback == null
                ? AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC : fallback;
    }

    public void setSandboxBackend(AgentSecurityConfig.SandboxBackend backend) {
        this.sandboxBackend = backend == null ? AgentSecurityConfig.SandboxBackend.AUTO : backend;
    }

    /** v3：权限升级不再有独立的"完全访问审批"开关，统一由模式决策处理。 */
    public boolean requiresApproval(SandboxMode requestedMode) {
        return requestedMode == SandboxMode.DANGER_FULL_ACCESS;
    }

    /** Changes approval ergonomics only; callers must still pass all path/risk checks. */
    public void setApprovalMode(AgentSecurityConfig.ApprovalMode value) {
        this.approvalMode = value == null ? AgentSecurityConfig.ApprovalMode.AUTO : value;
        logger.info("SecurityGuard approval mode updated", Map.of("approvalMode", this.approvalMode.name()));
    }

    /** The live security configuration backing this guard (never null). */
    public AgentSecurityConfig securityConfig() {
        if (securityConfig == null) securityConfig = new AgentSecurityConfig();
        return securityConfig;
    }

    /** Read-only server-side preview; it never changes the guard or executes an operation. */
    public ApprovalPolicyEngine.PolicyDecision previewApproval(OperationDescriptor operation) {
        return new ApprovalPolicyEngine(this).evaluate(operation);
    }

    public String checkWorkingDir(String workingDir, SandboxMode mode) {
        if (mode == null || mode == SandboxMode.DANGER_FULL_ACCESS) return null;
        if (workingDir == null || workingDir.isEmpty()) return null;
        try {
            Path resolved = resolveRealPath(Paths.get(workingDir));
            Path root = resolveRealPath(Paths.get(workspace));
            return resolved.startsWith(root) ? null
                    : String.format("Access denied: Path '%s' is outside workspace '%s'", workingDir, workspace);
        } catch (Exception e) {
            return "Invalid working directory: " + e.getMessage();
        }
    }

    /** Checks a path that will be modified, including the READ_ONLY policy. */
    public String checkWritePath(String filePath) {
        return checkFilePath(filePath);
    }

    /** Path check used after a matching external-access approval. */
    public String checkFilePath(String filePath, boolean approvedExternalAccess) {
        if (approvedExternalAccess && isPathOutsideWorkspace(filePath)) {
            try {
                Path resolved = resolveRealPath(Paths.get(filePath));
                String protectedError = checkProtectedPath(resolved, filePath);
                if (protectedError != null) return protectedError;
                return null;
            } catch (Exception e) {
                return "Invalid file path: " + e.getMessage();
            }
        }
        return checkFilePath(filePath);
    }

    public String checkWritePath(String filePath, boolean approvedExternalAccess) {
        return checkFilePath(filePath, approvedExternalAccess);
    }

    public boolean isPathOutsideWorkspace(String filePath) {
        try {
            return !resolveRealPath(Paths.get(filePath)).startsWith(resolveRealPath(Paths.get(workspace)));
        } catch (Exception e) {
            return true;
        }
    }

    /** 同 {@link #isPathOutsideWorkspace(String)}，额外认会话当前工作空间（命令执行路径专用）。 */
    public boolean isPathOutsideWorkspace(String filePath, String sessionWorkspace) {
        try {
            Path resolved = resolveRealPath(Paths.get(filePath));
            return !WorkspaceScope.withinAnyRoot(workspace, sessionWorkspace, resolved);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 应用命令审批规则（v3）。规则本身由 {@link CommandRuleMatcher} 消费；
     * guard 只记录规则列表是否可用，用于加载故障时的保守拒绝。
     */
    public void setCommandRules(java.util.List<AgentSecurityConfig.CommandRule> rules) {
        this.commandRules = rules == null ? null : new ArrayList<>();
        logger.info("SecurityGuard command rules updated", Map.of(
            "ruleCount", rules == null ? "0" : String.valueOf(rules.size())
        ));
    }

    /**
     * 检查路径是否命中受保护文件列表
     * 
     * @param resolvedPath 已解析符号链接的绝对路径
     * @param originalPath 原始路径（用于日志）
     * @return 如果命中受保护文件则返回错误消息，否则返回 null
     */
    private String checkProtectedPath(Path resolvedPath, String originalPath) {
        for (Path protectedPath : protectedPaths) {
            if (resolvedPath.equals(protectedPath)) {
                logger.warn("File path blocked (protected sensitive file)", Map.of(
                    "path", originalPath,
                    "resolved", resolvedPath.toString(),
                    "protectedPath", protectedPath.toString()
                ));
                return String.format(
                    "Access denied: '%s' is a protected sensitive file and cannot be read or modified",
                    originalPath
                );
            }
        }
        return null;
    }

    /**
     * 构建默认受保护文件路径列表
     * 
     * 这些文件包含敏感信息（如 API Key），即使在 workspace 内也禁止模型访问。
     * 使用 resolveRealPath 解析符号链接，防止通过符号链接访问受保护文件。
     */
    private List<Path> buildDefaultProtectedPaths() {
        String home = System.getProperty("user.home");
        List<Path> paths = new ArrayList<>();
        try {
            paths.add(resolveRealPath(Paths.get(home, ".glados", "config.json")));
            paths.add(resolveRealPath(Paths.get(home, ".glados", ".env")));
        } catch (IOException e) {
            // 回退到 normalize，确保至少有基本保护
            logger.warn("Failed to resolve real paths for protected files, falling back to normalize", 
                Map.of("error", e.getMessage()));
            paths.add(Paths.get(home, ".glados", "config.json").toAbsolutePath().normalize());
            paths.add(Paths.get(home, ".glados", ".env").toAbsolutePath().normalize());
        }
        return paths;
    }

    /**
     * 规范化工作空间路径
     */
    private String normalizeWorkspacePath(String path) {
        if (path == null || path.isEmpty()) {
            return System.getProperty("user.home") + "/.glados/workspace";
        }

        // 展开 ~ 为用户主目录
        if (path.startsWith("~")) {
            path = System.getProperty("user.home") + path.substring(1);
        }

        try {
            return Paths.get(path).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            logger.error("Failed to normalize workspace path", Map.of("path", path, "error", e.getMessage()));
            return path;
        }
    }

}
