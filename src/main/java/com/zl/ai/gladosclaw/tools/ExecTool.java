package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.RuntimeEnvironmentDetector;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.security.SandboxUnavailableException;
import com.zl.ai.gladosclaw.security.ProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SystemProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SensitiveOperationApproval;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shell 命令执行工具。
 * 
 * 允许 AI Agent 执行系统命令，支持跨平台（Windows/Linux/macOS）。
 * 
 * 核心功能：
 * - 执行 Shell 命令并捕获输出
 * - 支持自定义工作目录
 * - 超时控制和进程管理
 * - 集成安全检查机制
 * 
 * 安全警告：
 * 此工具允许执行任意系统命令，请务必配合 SecurityGuard 使用，
 * 避免执行危险命令（如 rm -rf、格式化等）。
 */
public class ExecTool implements Tool, ExecutionContextAware, SecurityApprovalAware {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("exec");
    
    private static final int MAX_OUTPUT_LENGTH = 10000;         // 输出最大长度
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;     // 默认超时时间（秒）
    private static final long THREAD_JOIN_TIMEOUT_MS = 1000;    // 线程等待超时（毫秒）
    
    private final SecurityGuard securityGuard;   // 安全守卫（可选）
    private final ProcessSandboxProvider sandboxProvider;
    private final String workingDir;             // 默认工作目录
    private long timeoutSeconds;           // 命令超时时间
    private volatile String pythonExecutablePath = "";
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();

    public ExecTool(String workingDir) {
        this(workingDir, null);
    }

    public ExecTool(String workingDir, SecurityGuard securityGuard) {
        this(workingDir, securityGuard, DEFAULT_TIMEOUT_SECONDS);
    }

    public ExecTool(String workingDir, SecurityGuard securityGuard, long timeoutSeconds) {
        this(workingDir, securityGuard, timeoutSeconds, new SystemProcessSandboxProvider());
    }

    public ExecTool(String workingDir, SecurityGuard securityGuard, long timeoutSeconds,
                    ProcessSandboxProvider sandboxProvider) {
        this.securityGuard = securityGuard;
        this.sandboxProvider = sandboxProvider == null ? new SystemProcessSandboxProvider() : sandboxProvider;
        this.workingDir = workingDir;
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
    }

    public void setTimeoutSeconds(long timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
    }

    /**
     * Sets the Python executable or a directory containing it.  The value is
     * applied to every subsequently spawned shell process.
     */
    public void setPythonExecutablePath(String path) {
        this.pythonExecutablePath = path == null ? "" : path.trim();
    }

    public String getPythonExecutablePath() {
        return pythonExecutablePath;
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) executionContext.remove(); else executionContext.set(context);
    }

    public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); }

    @Override
    public String name() {
        return "exec";
    }
    
    @Override
    public String description() {
        return "执行 Shell 命令并返回输出。请谨慎使用。";
    }
    
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        
        Map<String, Object> properties = new HashMap<>();
        
        Map<String, Object> commandParam = new HashMap<>();
        commandParam.put("type", "string");
        commandParam.put("description", "要执行的 Shell 命令");
        properties.put("command", commandParam);
        
        Map<String, Object> workingDirParam = new HashMap<>();
        workingDirParam.put("type", "string");
        workingDirParam.put("description", "命令的可选工作目录");
        properties.put("working_dir", workingDirParam);
        Map<String, Object> permissionParam = new HashMap<>();
        permissionParam.put("type", "string");
        permissionParam.put("enum", new String[]{"workspace-write", "danger-full-access"});
        permissionParam.put("description", "申请一次性提升沙箱权限；必须同时提供 justification，将在主对话中等待用户审批");
        properties.put("sandbox_permissions", permissionParam);
        Map<String, Object> justificationParam = new HashMap<>();
        justificationParam.put("type", "string");
        justificationParam.put("description", "说明本次命令为什么需要更高权限");
        properties.put("justification", justificationParam);
        
        params.put("properties", properties);
        params.put("required", new String[]{"command"});
        
        return params;
    }
    
    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String command = (String) args.get("command");
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("命令参数是必需的");
        }
        
        // 解析工作目录
        SandboxMode requestedMode = parseRequestedMode(args.get("sandbox_permissions"));
        SandboxMode executionMode = effectiveSandboxPolicy().mode();
        boolean upgradedViaApproval = false;
        if (requestedMode != null && requestedMode.ordinal() > executionMode.ordinal()) {
            if (securityGuard == null || !securityGuard.requiresApproval(requestedMode)
                    || approvalService == null) {
                return "Error: permission denied; no approval channel is available for " + requestedMode;
            }
            String justification = String.valueOf(args.getOrDefault("justification", ""));
            if (justification.isBlank()) return "Error: justification is required for permission upgrade";
            SecurityApprovalService.ApprovalDecision decision = approvalService.requestDecision(
                    approvalSessionKey.get(), requestedMode.name(),
                    justification, command, String.valueOf(args.getOrDefault("working_dir", workingDir)));
            if (decision == SecurityApprovalService.ApprovalDecision.DENIED) {
                return "Error: permission denied by user or approval timed out";
            }
            executionMode = requestedMode;
            upgradedViaApproval = true;
        }

        String cwd = resolveWorkingDir((String) args.get("working_dir"));

        // 敏感操作审批：命中命令黑名单的高危命令先征询用户。
        // 仅绕过本次调用的关键词黑名单；不改沙箱模式、不改工作目录/沙箱可用性检查，
        // P0-03 内联解释器向量保持硬拦截。若本次调用已通过模式升级审批
        // （用户在审批卡片中已看到并批准该命令），则不重复弹卡。
        boolean sensitiveApproved = false;
        if (!upgradedViaApproval
                && securityGuard != null && securityGuard.isRequireApprovalForSensitiveOperations()
                && approvalService != null) {
            String matchedPattern = securityGuard.matchApprovableSensitiveCommand(command);
            if (matchedPattern != null
                    && SensitiveOperationApproval.allowed(approvalService, approvalSessionKey.get(),
                            matchedPattern, command, String.valueOf(args.getOrDefault("working_dir", workingDir)))) {
                sensitiveApproved = true;
            }
        }

        // 安全检查
        String securityError = performSecurityChecks(command, cwd, executionMode, sensitiveApproved);
        if (securityError != null) {
            return "错误: " + securityError;
        }
        
        logger.info("Executing command", Map.of("command", command, "cwd", cwd));
        
        // 执行命令并获取结果
        try {
            return executeCommand(command, cwd, executionMode);
        } catch (Exception e) {
            throw new ToolException("执行命令失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 解析工作目录。
     * 
     * 优先级：参数指定 > 构造函数指定 > 系统当前目录
     * 
     * @param workingDirArg 参数中的工作目录
     * @return 最终使用的工作目录路径
     */
    private String resolveWorkingDir(String workingDirArg) {
        if (workingDirArg != null && !workingDirArg.isEmpty()) {
            return workingDirArg;
        }
        if (workingDir != null && !workingDir.isEmpty()) {
            return workingDir;
        }
        return System.getProperty("user.dir");
    }
    
    /**
     * 执行安全检查。
     * 
     * @param command 要执行的命令
     * @param cwd 工作目录
     * @return 错误信息，无错误则返回 null
     */
    private String performSecurityChecks(String command, String cwd, SandboxMode executionMode,
                                         boolean sensitiveApproved) {
        AgentExecutionContext context = executionContext.get();
        if (context != null && !context.toolInvocationPolicy().processAllowed()) {
            return "当前执行上下文禁止外部进程";
        }
        // 检查工作目录
        if (securityGuard != null) {
            String error = securityGuard.checkWorkingDir(cwd, executionMode);
            if (error != null) {
                return error;
            }
        }

        // 检查命令安全性。系统沙箱优先；后端不可用时保留当前应用级拦截兜底。
        String commandError = guardCommand(command, sensitiveApproved);
        if (commandError != null) return commandError;
        if (executionMode != SandboxMode.DANGER_FULL_ACCESS) {
            SandboxMode mode = executionMode;
            boolean systemRequested = securityGuard == null
                    || securityGuard.getSandboxBackend()
                    != com.zl.ai.gladosclaw.config.AgentSecurityConfig.SandboxBackend.APPLICATION;
            if (systemRequested && !sandboxProvider.isAvailable(mode)) {
                logger.warn("System process sandbox unavailable; falling back to application-level exec block",
                        Map.of("workspace", securityGuard.getWorkspace(), "os", System.getProperty("os.name", "unknown")));
                if (securityGuard.getApplicationFallback()
                        != com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApplicationFallback.BLOCK_EXEC) {
                    return null;
                }
                return "系统级沙箱不可用，已降级为应用级拦截；工作空间限制开启时已禁用 exec";
            }
        }
        return null;
    }
    
    /**
     * 执行命令并捕获输出。
     * 
     * @param command 要执行的命令
     * @param cwd 工作目录
     * @return 命令输出结果
     * @throws Exception 执行失败时抛出异常
     */
    private String executeCommand(String command, String cwd, SandboxMode executionMode) throws Exception {
        // 构建进程
        Process process = buildProcess(command, cwd, executionMode);
        
        // 捕获输出
        CommandOutput output = captureOutput(process);
        
        // 等待进程完成，同时观察执行上下文的取消令牌。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean finished = false;
        boolean cancelled = false;
        while (!finished) {
            AgentExecutionContext context = executionContext.get();
            if (context != null && context.cancellationToken().isCancelled()) {
                cancelled = true;
                process.destroyForcibly();
                break;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            finished = process.waitFor(Math.min(100, TimeUnit.NANOSECONDS.toMillis(remaining)),
                    TimeUnit.MILLISECONDS);
        }
        
        // 等待输出读取线程完成
        output.waitForThreads();
        
        // 处理超时或执行级取消。轮询等待保证取消不会被固定 timeout 阻塞。
        if (!finished) {
            process.destroyForcibly();
            try {
                process.waitFor(30, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return cancelled ? "错误: 命令已取消" : "错误: 命令超时，超过 " + timeoutSeconds + " 秒";
        }
        
        // 构建结果
        return buildResult(output, process.exitValue());
    }
    
    /**
     * 构建命令执行进程。
     * 
     * @param command 要执行的命令
     * @param cwd 工作目录
     * @return 启动的进程对象
     * @throws Exception 启动失败时抛出异常
     */
    private Process buildProcess(String command, String cwd, SandboxMode executionMode) throws Exception {
        String[] shellCmd = getShellCommand(command);

        if (executionMode != SandboxMode.DANGER_FULL_ACCESS && (securityGuard == null || securityGuard.getSandboxBackend()
                != com.zl.ai.gladosclaw.config.AgentSecurityConfig.SandboxBackend.APPLICATION)) {
            SandboxInvocationPolicy policy = new SandboxInvocationPolicy(executionMode,
                    java.nio.file.Path.of(securityGuard == null ? cwd : securityGuard.getWorkspace()), false, "exec", false);
            try {
                shellCmd = sandboxProvider.confine(shellCmd, policy).argv();
            } catch (SandboxUnavailableException e) {
                logger.warn("System sandbox disappeared during invocation; using application-level fallback",
                        Map.of("error", e.getMessage()));
                throw new IllegalStateException("系统级沙箱不可用，已降级为应用级拦截；exec 未执行", e);
            }
        }

        ProcessBuilder pb = new ProcessBuilder(shellCmd);
        pb.directory(Paths.get(cwd).toFile());
        pb.redirectErrorStream(false);
        configurePythonEnvironment(pb);
        
        return pb.start();
    }

    private boolean isRestrictedExecution() {
        return (securityGuard != null && securityGuard.isRestrictToWorkspace())
                || (executionContext.get() != null
                && executionContext.get().toolInvocationPolicy().sandboxPolicy().mode() != SandboxMode.DANGER_FULL_ACCESS);
    }

    private SandboxMode parseRequestedMode(Object value) {
        if (value == null) return null;
        return switch (String.valueOf(value).trim().toLowerCase()) {
            case "workspace-write", "workspace_write" -> SandboxMode.WORKSPACE_WRITE;
            case "danger-full-access", "danger_full_access" -> SandboxMode.DANGER_FULL_ACCESS;
            default -> null;
        };
    }

    private SandboxInvocationPolicy effectiveSandboxPolicy() {
        if (securityGuard != null && securityGuard.isRestrictToWorkspace()) {
            return new SandboxInvocationPolicy(securityGuard.getSandboxMode(),
                    java.nio.file.Path.of(securityGuard.getWorkspace()), false, "exec", false);
        }
        AgentExecutionContext context = executionContext.get();
        return context == null
                ? new SandboxInvocationPolicy(SandboxMode.DANGER_FULL_ACCESS,
                java.nio.file.Path.of(workingDir == null ? System.getProperty("user.dir") : workingDir), true, "exec", false)
                : context.toolInvocationPolicy().sandboxPolicy();
    }

    /**
     * Make the configured interpreter visible to shell commands such as
     * {@code python3 script.py}.  This keeps existing skills compatible while
     * also exposing an explicit path for scripts that inspect the environment.
     */
    private void configurePythonEnvironment(ProcessBuilder pb) {
        String configured = pythonExecutablePath;
        if (configured == null || configured.isBlank()) {
            return;
        }

        String resolved = RuntimeEnvironmentDetector.resolveConfiguredExecutable(
                configured, "python3", "python");
        if (resolved == null) {
            resolved = configured;
        }

        Map<String, String> environment = pb.environment();
        environment.put("GLADOS_PYTHON", resolved);
        environment.put("PYTHON", resolved);
        environment.put("PYTHON3", resolved);

        String pathEntry = null;
        try {
            java.nio.file.Path configuredPath = java.nio.file.Paths.get(configured);
            if (configuredPath.toString().startsWith("~")) {
                configuredPath = java.nio.file.Paths.get(System.getProperty("user.home"),
                        configuredPath.toString().substring(2));
            }
            if (java.nio.file.Files.isDirectory(configuredPath)) {
                pathEntry = configuredPath.toAbsolutePath().normalize().toString();
            } else if (resolved.contains("/") || resolved.contains("\\")) {
                pathEntry = java.nio.file.Paths.get(resolved).toAbsolutePath().normalize()
                        .getParent().toString();
            }
        } catch (RuntimeException ignored) {
            // An invalid configured path is left to the shell to report.
        }
        if (pathEntry != null && !pathEntry.isBlank()) {
            String currentPath = environment.get("PATH");
            String separator = java.io.File.pathSeparator;
            environment.put("PATH", pathEntry + separator
                    + (currentPath == null ? "" : currentPath));
        }
    }
    
    /**
     * 获取适合当前操作系统的 Shell 命令。
     * 
     * @param command 原始命令
     * @return Shell 命令数组
     */
    private String[] getShellCommand(String command) {
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("win")) {
            return new String[]{"cmd", "/c", command};
        } else {
            return new String[]{"sh", "-c", command};
        }
    }
    
    /**
     * 捕获命令输出。
     * 
     * 使用独立线程读取 stdout 和 stderr，避免缓冲区填满导致的死锁。
     * 
     * @param process 进程对象
     * @return 命令输出对象
     */
    private CommandOutput captureOutput(Process process) {
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        
        Thread stdoutThread = createOutputThread(process.getInputStream(), stdout, "exec-stdout");
        Thread stderrThread = createOutputThread(process.getErrorStream(), stderr, "exec-stderr");
        
        stdoutThread.start();
        stderrThread.start();
        
        return new CommandOutput(stdout, stderr, stdoutThread, stderrThread);
    }
    
    /** 编码探测优先级列表 */
    private static final String[] CHARSET_CANDIDATES = {"UTF-8", "GBK", "GB2312", "windows-1252"};

    /**
     * 创建输出读取线程——带编码探测。
     * <p>
     * 不再依赖 JVM 默认编码，改为先用 UTF-8 解码；若产生替换字符（U+FFFD）则回退到
     * GBK / GB2312 / windows-1252，选第一个解码后不含替换字符的结果。
     * </p>
     */
    private Thread createOutputThread(InputStream inputStream,
                                      StringBuilder output, String threadName) {
        return new Thread(() -> {
            try {
                ByteArrayOutputStream captured = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                int total = 0;
                while ((read = inputStream.read(buffer)) != -1) {
                    int allowed = Math.min(read, Math.max(0, MAX_OUTPUT_LENGTH - total));
                    if (allowed > 0) captured.write(buffer, 0, allowed);
                    total += read;
                    // Keep draining after the cap so the child process cannot
                    // block on a full pipe; bytes beyond the cap are discarded.
                }
                byte[] raw = captured.toByteArray();
                if (raw.length == 0) return;
                String text = decodeWithDetection(raw);
                synchronized (output) {
                    output.append(text);
                }
            } catch (Exception e) {
                logger.debug("Output reader thread exception", Map.of(
                    "thread", threadName,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
                ));
            }
        }, threadName);
    }

    /**
     * 顺序尝试多个编码解码字节数组，返回第一个不含 U+FFFD 的结果。
     * 若所有候选编码都产生乱码，使用最后一个候选（尽力而为）。
     */
    private static String decodeWithDetection(byte[] raw) {
        for (String charset : CHARSET_CANDIDATES) {
            String s = new String(raw, java.nio.charset.Charset.forName(charset));
            if (s.indexOf('�') < 0) {
                return s;
            }
        }
        // 都失败就使用 GBK 做最终兜底（中文环境最常见）
        try {
            return new String(raw, java.nio.charset.Charset.forName("GBK"));
        } catch (Exception e) {
            return new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        }
    }
    
    /**
     * 构建执行结果。
     * 
     * @param output 命令输出
     * @param exitCode 退出代码
     * @return 格式化的结果字符串
     */
    private String buildResult(CommandOutput output, int exitCode) {
        String result = output.getStdout();
        
        // 添加 stderr
        if (!output.getStderr().isEmpty()) {
            result += "\nSTDERR:\n" + output.getStderr();
        }
        
        // 添加退出代码
        if (exitCode != 0) {
            result += "\n退出代码: " + exitCode;
        }
        
        // 处理空输出
        if (result.isEmpty()) {
            result = "(无输出)";
        }
        
        // 截断过长输出
        return truncateIfNeeded(result);
    }
    
    /**
     * 截断过长的输出。
     * 
     * @param result 原始结果
     * @return 可能被截断的结果
     */
    private String truncateIfNeeded(String result) {
        if (result.length() > MAX_OUTPUT_LENGTH) {
            int remaining = result.length() - MAX_OUTPUT_LENGTH;
            return result.substring(0, MAX_OUTPUT_LENGTH) 
                    + "\n... (已截断，还有 " + remaining + " 个字符)";
        }
        return result;
    }
    
    /**
     * 检查命令安全性。
     * 
     * @param command 要执行的命令
     * @return 错误信息，无错误则返回 null
     */
    private String guardCommand(String command, boolean sensitiveApproved) {
        if (securityGuard != null) {
            return securityGuard.checkCommand(command, sensitiveApproved);
        }

        // 未启用 SecurityGuard 时发出警告
        logger.warn("命令执行未启用 SecurityGuard，存在安全风险");
        return null;
    }
    
    /**
     * 命令输出封装类。
     */
    private static class CommandOutput {
        private final StringBuilder stdout;
        private final StringBuilder stderr;
        private final Thread stdoutThread;
        private final Thread stderrThread;
        
        CommandOutput(StringBuilder stdout, StringBuilder stderr, 
                     Thread stdoutThread, Thread stderrThread) {
            this.stdout = stdout;
            this.stderr = stderr;
            this.stdoutThread = stdoutThread;
            this.stderrThread = stderrThread;
        }
        
        String getStdout() {
            synchronized (stdout) {
                return stdout.toString();
            }
        }
        
        String getStderr() {
            synchronized (stderr) {
                return stderr.toString();
            }
        }
        
        void waitForThreads() {
            try {
                stdoutThread.join(THREAD_JOIN_TIMEOUT_MS);
                stderrThread.join(THREAD_JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
