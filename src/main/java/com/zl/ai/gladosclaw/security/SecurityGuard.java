package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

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
    
    private final String workspace;
    private volatile SandboxMode sandboxMode;
    private volatile boolean allowWorkspaceOutsideAccess;
    private volatile AgentSecurityConfig.ApplicationFallback applicationFallback;
    private volatile AgentSecurityConfig.SandboxBackend sandboxBackend = AgentSecurityConfig.SandboxBackend.AUTO;
    private volatile boolean requireApprovalForDangerFullAccess = true;
    private volatile boolean requireApprovalForSensitiveOperations = true;
    private volatile List<Pattern> commandBlacklist;
    private final List<Path> protectedPaths;
    private boolean commandBlacklistEnabled;

    /**
     * workspace 限制开启时禁止的"解释器内联执行"向量（P0-03 加固）。
     *
     * <p>命令黑名单只能匹配关键词，无法解释参数内的任意代码（如
     * {@code python -c 'open(...)'}、{@code powershell -Command "Get-Content C:\secret"}）。
     * 这些向量可在不经过路径解析的参数里读写 workspace 外部资源。
     * 因此当 {@code restrictToWorkspace} 开启时，直接拦截以下组合：</p>
     *
     * <ul>
     *   <li>{@code python/python3/py -c|-C|-e}、{@code node -e}、{@code perl -e}、
     *       {@code ruby -e}、{@code php -r}</li>
     *   <li>{@code powershell/pwsh -Command|-EncodedCommand}</li>
     *   <li>{@code bash/sh/zsh/ksh/dash -c}、{@code cmd /c|/k}（嵌套 shell 逃逸）</li>
     * </ul>
     */
    private static final Pattern INTERPRETER_INLINE_EXEC_PATTERN = Pattern.compile(
            "(?i)\\b("
            + "python(?:\\d+(?:\\.\\d+)*)?|py|python3|perl|ruby|node|php|powershell(?:\\.exe)?|pwsh|"
            + "bash|sh|zsh|ksh|dash|cmd(?:\\.exe)?"
            + ")\\b\\s+"
            + "("
            + "-(?:[a-z0-9]*[cCeE]|[a-z0-9]*Command|EncodedCommand)|"
            + "/[cCkK]|"
            + "--command|--eval|--execute|--exec"
            + ")");

    /**
     * 构造函数 - 使用默认命令黑名单
     */
    public SecurityGuard(String workspace, boolean restrictToWorkspace) {
        this(workspace, restrictToWorkspace, null, true);
    }

    /**
     * 构造函数 - 使用自定义命令黑名单
     */
    public SecurityGuard(String workspace, boolean restrictToWorkspace, List<String> customBlacklist) {
        this(workspace, restrictToWorkspace, customBlacklist, true);
    }

    /**
     * 构造函数 - 完整参数
     */
    public SecurityGuard(String workspace, boolean restrictToWorkspace,
                        List<String> customBlacklist, boolean commandBlacklistEnabled) {
        this(workspace,
                restrictToWorkspace ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS,
                customBlacklist, commandBlacklistEnabled,
                AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC);
    }

    /** Creates a guard from the unified environment security configuration. */
    public SecurityGuard(String workspace, AgentSecurityConfig securityConfig) {
        this(workspace,
                securityConfig == null ? SandboxMode.WORKSPACE_WRITE : securityConfig.getEffectiveSandboxMode(),
                securityConfig == null ? null : securityConfig.getApplicationGuard().getCommandBlacklist(),
                securityConfig == null || securityConfig.getApplicationGuard().isCommandBlacklistEnabled(),
                securityConfig == null ? AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC
                        : securityConfig.getApplicationFallback());
        this.sandboxBackend = securityConfig == null ? AgentSecurityConfig.SandboxBackend.AUTO
                : securityConfig.getSandboxBackend();
        if (securityConfig != null) {
            this.requireApprovalForDangerFullAccess = securityConfig.isRequireApprovalForDangerFullAccess();
            this.requireApprovalForSensitiveOperations = securityConfig.isRequireApprovalForSensitiveOperations();
            this.allowWorkspaceOutsideAccess = securityConfig.isAllowWorkspaceOutsideAccess();
        }
    }

    private SecurityGuard(String workspace, SandboxMode sandboxMode,
                          List<String> customBlacklist, boolean commandBlacklistEnabled,
                          AgentSecurityConfig.ApplicationFallback applicationFallback) {
        this.workspace = normalizeWorkspacePath(workspace);
        this.sandboxMode = sandboxMode == SandboxMode.READ_ONLY
                ? SandboxMode.WORKSPACE_WRITE
                : (sandboxMode == null ? SandboxMode.WORKSPACE_WRITE : sandboxMode);
        this.applicationFallback = applicationFallback == null
                ? AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC : applicationFallback;
        this.commandBlacklist = (customBlacklist != null && !customBlacklist.isEmpty())
                ? buildCommandBlacklist(customBlacklist) : buildDefaultCommandBlacklist();
        this.protectedPaths = buildDefaultProtectedPaths();
        this.commandBlacklistEnabled = commandBlacklistEnabled;

        logger.info("SecurityGuard initialized", Map.of(
            "workspace", this.workspace,
            "sandboxMode", this.sandboxMode,
            "applicationFallback", this.applicationFallback,
            "blacklistRules", commandBlacklist.size(),
            "blacklistEnabled", commandBlacklistEnabled,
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
    private Path resolveRealPath(Path path) throws IOException {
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
     * 检查命令是否允许执行
     * 
     * @param command 待检查的 shell 命令
     * @return 如果被阻止则返回错误消息，允许则返回 null
     */
    public String checkCommand(String command) {
        return checkCommand(command, false);
    }

    /**
     * 检查命令是否允许执行。
     *
     * @param command 待检查的 shell 命令
     * @param sensitiveApproved 本次调用是否已通过敏感操作审批（仅绕过可审批的黑名单规则）
     * @return 如果被阻止则返回错误消息，允许则返回 null
     */
    public String checkCommand(String command, boolean sensitiveApproved) {
        if (command == null || command.isEmpty()) {
            return "Command is required";
        }

        // P0-03：workspace 限制开启时，禁止解释器内联执行向量（独立于命令黑名单开关，不可被审批绕过）。
        // 黑名单无法解释参数内的任意代码，这类向量可绕过路径校验读写 workspace 外部资源。
        if (isRestrictToWorkspace() && INTERPRETER_INLINE_EXEC_PATTERN.matcher(command).find()) {
            logger.warn("Command blocked: inline interpreter execution under workspace restriction", Map.of(
                    "command", command));
            return "Command blocked: 工作空间限制开启时禁止解释器内联执行（如 python -c / powershell -Command / bash -c），请改用工作空间内的脚本文件。";
        }

        // 用户关闭了命令黑名单，放行所有命令
        if (!commandBlacklistEnabled) {
            return null;
        }

        // 检查命令是否匹配黑名单
        for (Pattern pattern : commandBlacklist) {
            if (pattern.matcher(command).find()) {
                // 对于 workspace 内豁免类规则，若命令在 workspace 内执行则放行
                if (isWorkspaceExemptPattern(pattern) && isCommandWithinWorkspace(command)) {
                    logger.info("Command allowed within workspace (exempt pattern)", Map.of(
                        "command", command,
                        "pattern", pattern.pattern()
                    ));
                    continue;
                }
                // 敏感操作审批仅绕过可审批的高危规则；不可审批的规则（如磁盘操作、fork 炸弹）仍然硬拦截
                if (sensitiveApproved && !isNeverApprovable(pattern)) {
                    logger.info("Command allowed by sensitive-operation approval", Map.of(
                        "command", command,
                        "pattern", pattern.pattern()
                    ));
                    continue;
                }
                logger.warn("Command blocked by blacklist", Map.of(
                    "command", command,
                    "pattern", pattern.pattern()
                ));
                return String.format(
                    "Command blocked by safety guard (dangerous pattern detected): %s",
                    pattern.pattern()
                );
            }
        }

        return null; // 允许执行
    }

    /**
     * 判断命令命中的黑名单规则是否可通过敏感操作审批放行。
     *
     * <p>当命令确实会被黑名单拦截（非 workspace 内豁免），且命中规则不属于
     * "不可审批"集合时，返回该规则的展示文本（用于审批理由）；否则返回
     * {@code null}（表示应保持硬拦截，或命令本就允许）。</p>
     *
     * <p>不变量：返回值非 {@code null} 当且仅当 {@code checkCommand(command, true)} 返回 {@code null}。</p>
     */
    public String matchApprovableSensitiveCommand(String command) {
        if (command == null || command.isEmpty()) return null;
        // 内联解释器向量不可审批
        if (isRestrictToWorkspace() && INTERPRETER_INLINE_EXEC_PATTERN.matcher(command).find()) return null;
        // 黑名单已关闭，命令不受限，无需审批
        if (!commandBlacklistEnabled) return null;
        // 任一不可审批规则命中 → 不可审批获胜，整体硬拦截
        for (Pattern pattern : commandBlacklist) {
            if (pattern.matcher(command).find() && isNeverApprovable(pattern)) return null;
        }
        // 返回首个非豁免的可审批匹配规则
        for (Pattern pattern : commandBlacklist) {
            if (pattern.matcher(command).find()) {
                if (isWorkspaceExemptPattern(pattern) && isCommandWithinWorkspace(command)) continue;
                return pattern.pattern();
            }
        }
        return null;
    }

    /**
     * 判断该黑名单规则是否属于"workspace 内可豁免"类型。
     *
     * 删除类命令（rm、rmdir、del）在 workspace 内是合法的构建/清理操作，
     * 允许豁免。磁盘操作、sudo、fork 炸弹等无论在哪都危险，不可豁免。
     *
     * 匹配使用 Pattern.quote() 后的格式：\\b\\Q<keyword>\\E
     */
    private boolean isWorkspaceExemptPattern(Pattern pattern) {
        String patternStr = pattern.pattern();
        // 检查转义后的关键词是否以豁免的命令开头
        return patternStr.contains("\\Qrm ")      // rm 系列命令
            || patternStr.contains("\\Qrm\\E")    // 单独的 rm
            || patternStr.contains("\\Qdel ")     // del 系列命令
            || patternStr.contains("\\Qdel\\E")   // 单独的 del
            || patternStr.contains("\\Qrmdir");   // rmdir 系列命令
    }

    /**
     * 不可通过敏感操作审批放行的黑名单规则。
     *
     * 磁盘操作、内核模块、fork 炸弹、环境变量篡改等即使经用户审批也不应放行，
     * 始终硬拦截。其余黑名单规则（sudo、shutdown、rm 等）可由用户一次性批准。
     */
    private static final List<String> NEVER_APPROVE_KEYWORDS = List.of(
            ":(){ :|:& };:",   // fork 炸弹
            "LD_PRELOAD",      // 环境变量篡改
            "chattr",          // 属性篡改
            "insmod", "rmmod", "modprobe", // 内核模块
            "format", "mkfs", "diskpart", "fdisk", "dd if=" // 磁盘操作
    );

    private boolean isNeverApprovable(Pattern pattern) {
        String patternStr = pattern.pattern();
        for (String keyword : NEVER_APPROVE_KEYWORDS) {
            if (patternStr.contains("\\Q" + keyword + "\\E")) return true;
        }
        return false;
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
        if (workspace == null || workspace.isEmpty()) {
            return false;
        }
        
        try {
            Path resolvedWorkspace = resolveRealPath(Paths.get(workspace));
            
            // 检测 "cd <path>" 模式，判断切换的目录是否在 workspace 内
            Pattern cdPattern = Pattern.compile("(?:^|&&|;|\\|\\|)\\s*cd\\s+([^\\s&;|]+)");
            Matcher cdMatcher = cdPattern.matcher(command);
            while (cdMatcher.find()) {
                String cdPath = cdMatcher.group(1);
                // Windows 下 cd "带引号路径" 会把引号一起捕获，去掉首尾引号再解析
                if (cdPath.length() >= 2) {
                    char first = cdPath.charAt(0);
                    char last = cdPath.charAt(cdPath.length() - 1);
                    if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                        cdPath = cdPath.substring(1, cdPath.length() - 1);
                    }
                }
                try {
                    Path resolvedCdPath = resolveRealPath(Paths.get(cdPath));
                    if (resolvedCdPath.startsWith(resolvedWorkspace)) {
                        return true;
                    }
                } catch (Exception ignored) {
                    // 路径解析失败，跳过此条
                }
            }
            
            // 检测命令中出现的绝对路径，判断是否都在 workspace 内
            Pattern absolutePathPattern = Pattern.compile("(?<![\\w])((?:/[\\w.\\-]+)+)");
            Matcher pathMatcher = absolutePathPattern.matcher(command);
            boolean foundAbsolutePath = false;
            while (pathMatcher.find()) {
                String absolutePath = pathMatcher.group(1);
                foundAbsolutePath = true;
                try {
                    Path resolvedPath = resolveRealPath(Paths.get(absolutePath));
                    if (!resolvedPath.startsWith(resolvedWorkspace)) {
                        return false; // 存在不在 workspace 内的绝对路径，不豁免
                    }
                } catch (Exception ignored) {
                    // 路径解析失败，保守处理：不豁免
                    return false;
                }
            }
            
            // 命令中存在绝对路径且全部在 workspace 内
            return foundAbsolutePath;
            
        } catch (Exception e) {
            logger.warn("Failed to check if command is within workspace", Map.of(
                "command", command,
                "error", e.getMessage()
            ));
            return false;
        }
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
     * 获取工作空间路径
     */
    public String getWorkspace() {
        return workspace;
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

    public SandboxMode getSandboxMode() {
        return sandboxMode;
    }

    public void setSandboxMode(SandboxMode sandboxMode) {
        this.sandboxMode = sandboxMode == SandboxMode.READ_ONLY
                ? SandboxMode.WORKSPACE_WRITE
                : (sandboxMode == null ? SandboxMode.WORKSPACE_WRITE : sandboxMode);
        logger.info("SecurityGuard sandbox mode updated", Map.of("sandboxMode", this.sandboxMode));
    }

    public boolean isAllowWorkspaceOutsideAccess() { return allowWorkspaceOutsideAccess; }

    public void setAllowWorkspaceOutsideAccess(boolean value) {
        this.allowWorkspaceOutsideAccess = value;
        if (value) this.sandboxMode = SandboxMode.DANGER_FULL_ACCESS;
        else if (this.sandboxMode == SandboxMode.DANGER_FULL_ACCESS) this.sandboxMode = SandboxMode.WORKSPACE_WRITE;
        logger.info("SecurityGuard outside-workspace access updated",
                Map.of("allowWorkspaceOutsideAccess", value));
    }

    public AgentSecurityConfig.ApplicationFallback getApplicationFallback() {
        return applicationFallback;
    }

    public void setApplicationFallback(AgentSecurityConfig.ApplicationFallback fallback) {
        this.applicationFallback = fallback == null
                ? AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC : fallback;
    }

    public AgentSecurityConfig.SandboxBackend getSandboxBackend() {
        return sandboxBackend;
    }

    public void setSandboxBackend(AgentSecurityConfig.SandboxBackend backend) {
        this.sandboxBackend = backend == null ? AgentSecurityConfig.SandboxBackend.AUTO : backend;
    }

    public boolean requiresApproval(SandboxMode requestedMode) {
        return requestedMode == SandboxMode.DANGER_FULL_ACCESS && requireApprovalForDangerFullAccess;
    }

    public void setApprovalRequirements(boolean dangerFullAccess) {
        this.requireApprovalForDangerFullAccess = dangerFullAccess;
    }

    public boolean isRequireApprovalForSensitiveOperations() { return requireApprovalForSensitiveOperations; }

    public void setRequireApprovalForSensitiveOperations(boolean value) {
        this.requireApprovalForSensitiveOperations = value;
        logger.info("SecurityGuard sensitive-operation approval updated", Map.of(
            "requireApprovalForSensitiveOperations", value
        ));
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

    /**
     * 热更新命令黑名单开关（无需重启即可生效）。
     */
    public void setCommandBlacklistEnabled(boolean commandBlacklistEnabled) {
        this.commandBlacklistEnabled = commandBlacklistEnabled;
        logger.info("SecurityGuard command blacklist updated", Map.of(
            "commandBlacklistEnabled", commandBlacklistEnabled
        ));
    }

    /**
     * 热更新命令黑名单列表（无需重启即可生效）。
     * 传入空列表或 null 时回退到默认黑名单，确保旧配置升级后不丢失保护。
     */
    public void setCommandBlacklist(List<String> keywords) {
        this.commandBlacklist = (keywords != null && !keywords.isEmpty())
                ? buildCommandBlacklist(keywords)
                : buildDefaultCommandBlacklist();
        logger.info("SecurityGuard command blacklist rules updated", Map.of(
            "blacklistRules", commandBlacklist.size()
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
    
    /**
     * 构建默认命令黑名单（系统保留的高危命令）。
     * 使用纯文本关键词，每个关键词会自动以词边界匹配。
     */
    private List<Pattern> buildDefaultCommandBlacklist() {
        List<String> defaultKeywords = List.of(
            // --- 文件/目录删除 ---
            "rm",           // 兜底：匹配所有 rm 开头的命令
            "rm -rf",
            "rm -r",
            "rmdir",        // 兜底：匹配所有 rmdir 开头的命令
            "rmdir /s",
            "rmdir /q",
            "del",          // 兜底：匹配所有 del 开头的命令
            "del /f",
            "del /q",
            "del /s",

            // --- 磁盘操作 ---
            "format",
            "mkfs",
            "diskpart",
            "fdisk",
            "dd if=",

            // --- 系统操作 ---
            "shutdown",
            "reboot",
            "poweroff",
            "halt",
            "init 0",
            "init 6",

            // --- Fork 炸弹 ---
            ":(){ :|:& };:",

            // --- 权限提升 ---
            "sudo",
            "su ",

            // --- 进程终止 ---
            "killall -9",
            "pkill -9",
            "taskkill /f",

            // --- 定时任务 ---
            "crontab -r",

            // --- 环境变量篡改 ---
            "LD_PRELOAD",
            "chattr",

            // --- 内核模块 ---
            "insmod",
            "rmmod",
            "modprobe"
        );

        return buildCommandBlacklist(defaultKeywords);
    }

    /**
     * 从纯文本关键词构建命令黑名单。
     *
     * 每个关键词会自动添加词边界（\\b）前缀并使用 Pattern.quote() 转义，
     * 用户只需输入纯文本（如 "rm -rf"、"del /f"），无需编写正则表达式。
     *
     * 匹配逻辑：
     * - 单关键词 "rm" → 编译为 \\b\\Qrm\\E，匹配 "rm -rf"、"rm file" 但不会误匹配 "xterm" 或 "format"
     * - 多关键词 "rm -rf" → 编译为 \\b\\Qrm -rf\\E，精确匹配该命令
     */
    private List<Pattern> buildCommandBlacklist(List<String> keywords) {
        List<Pattern> compiled = new ArrayList<>();
        for (String keyword : keywords) {
            if (keyword == null || keyword.isBlank()) continue;
            try {
                // 保留尾部空格（如 "su "），仅去除首部空白
                String trimmed = keyword.stripLeading();
                String patternStr = "\\b" + Pattern.quote(trimmed);
                compiled.add(Pattern.compile(patternStr, Pattern.CASE_INSENSITIVE));
            } catch (Exception e) {
                logger.error("Failed to compile blacklist keyword", Map.of("keyword", keyword, "error", e.getMessage()));
            }
        }
        return compiled;
    }
    
    /**
     * 获取命令黑名单模式（用于调试）
     */
    public List<String> getBlacklistPatterns() {
        return commandBlacklist.stream()
            .map(Pattern::pattern)
            .toList();
    }
}
