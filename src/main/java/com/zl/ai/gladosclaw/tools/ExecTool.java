package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.RuntimeEnvironmentDetector;
import com.zl.ai.gladosclaw.execution.ExecBackend;
import com.zl.ai.gladosclaw.execution.ExecutionEnvironmentRegistry;
import com.zl.ai.gladosclaw.execution.ExecutionEnvironmentSnapshot;
import com.zl.ai.gladosclaw.execution.ExecutionPlan;
import com.zl.ai.gladosclaw.execution.ExecutionPlanException;
import com.zl.ai.gladosclaw.execution.ExecutionPlanFactory;
import com.zl.ai.gladosclaw.execution.WslWorkingDirectoryMode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.CommandRiskClassifier;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.SandboxInvocationPolicy;
import com.zl.ai.gladosclaw.security.SandboxMode;
import com.zl.ai.gladosclaw.security.SandboxUnavailableException;
import com.zl.ai.gladosclaw.security.SecretRedactor;
import com.zl.ai.gladosclaw.security.ProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SystemProcessSandboxProvider;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.ApprovalPolicyEngine;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.runtime.SideEffectOperation;
import com.zl.ai.gladosclaw.runtime.SideEffectOperationRegistry;
import lombok.Getter;
import lombok.Setter;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
public class ExecTool implements Tool, ExecutionContextAware, SecurityApprovalAware, WorkspaceAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("exec");

    private static final int MAX_OUTPUT_LENGTH = 10000;         // 输出最大长度
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;     // 默认超时时间（秒）
    private static final long THREAD_JOIN_TIMEOUT_MS = 1000;    // 线程等待超时（毫秒）
    private static final Pattern SENSITIVE_ENVIRONMENT_KEY = Pattern.compile(
            "(?i).*(TOKEN|SECRET|API[_-]?KEY|PASSWORD|PASSWD|COOKIE|AUTHORIZATION|PRIVATE[_-]?KEY|CREDENTIAL).*");
    private static final Set<String> EXECUTION_ENVIRONMENT_KEYS = Set.of(
            "PATH", "PATHEXT", "COMSPEC", "SYSTEMROOT", "WINDIR", "HOME", "USER", "USERNAME",
            "LOGNAME", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "TMP", "TEMP", "TMPDIR", "SHELL",
            "TERM", "LANG", "JAVA_HOME", "MAVEN_HOME", "GRADLE_HOME", "NODE_PATH", "VIRTUAL_ENV",
            "GOPATH", "GOROOT", "CARGO_HOME", "RUSTUP_HOME", "DOTNET_ROOT", "MSYSTEM", "WSLENV",
            "APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)");

    private final SecurityGuard securityGuard;   // 安全守卫（可选）
    private final ProcessSandboxProvider sandboxProvider;
    private final String workingDir;             // 默认工作目录
    private long timeoutSeconds;           // 命令超时时间
    private volatile ExecBackend execBackend = ExecBackend.AUTO;
    private volatile String wslDistribution = "";
    private volatile WslWorkingDirectoryMode wslWorkingDirectoryMode = WslWorkingDirectoryMode.AUTO;
    private final ExecutionEnvironmentRegistry environmentRegistry = new ExecutionEnvironmentRegistry();
    private final ThreadLocal<ExecutionPlan> pendingPlan = new ThreadLocal<>();
    @Getter
    private volatile String pythonExecutablePath = "";
    @Getter
    private volatile String nodeExecutablePath = "";
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();
    private final ThreadLocal<WorkspaceDeletionTracker.Result> workspaceDeletions = new ThreadLocal<>();

    public WorkspaceDeletionTracker.Result drainWorkspaceDeletions() {
        var result = workspaceDeletions.get();
        workspaceDeletions.remove();
        return result;
    }
    @Setter
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final SideEffectOperationRegistry operationRegistry = new SideEffectOperationRegistry();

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

    public void setNodeExecutablePath(String path) {
        this.nodeExecutablePath = path == null ? "" : path.trim();
    }

    public void setExecBackend(ExecBackend backend) { this.execBackend = backend == null ? ExecBackend.AUTO : backend; }
    public ExecBackend getExecBackend() { return execBackend; }
    public void setWslDistribution(String distro) { this.wslDistribution = distro == null ? "" : distro.trim(); }
    public String getWslDistribution() { return wslDistribution; }
    public void setWslWorkingDirectoryMode(WslWorkingDirectoryMode mode) {
        this.wslWorkingDirectoryMode = mode == null ? WslWorkingDirectoryMode.AUTO : mode;
    }
    public WslWorkingDirectoryMode getWslWorkingDirectoryMode() { return wslWorkingDirectoryMode; }
    public ExecutionEnvironmentSnapshot executionEnvironment(boolean refresh, boolean probeDistroCapabilities) {
        return environmentRegistry.get(resolveWorkingDir(null), refresh, probeDistroCapabilities);
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) executionContext.remove(); else executionContext.set(context);
    }

    public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); }
    @Override public void setExecutionWorkspace(String workspace) { if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace); }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }

    /** Describes the exact operation used by the approval and execution audit. */
    public OperationDescriptor describeOperation(Map<String, Object> args) {
        String command = args == null ? "" : String.valueOf(args.getOrDefault("command", ""));
        ExecutionPlan plan = null;
        try {
            plan = createExecutionPlan(args);
            pendingPlan.set(plan);
        } catch (ExecutionPlanException ignored) {
            pendingPlan.remove();
        }
        String cwd = plan == null ? resolveWorkingDir(args == null ? null : (String) args.get("working_dir")) : plan.originalCwd();
        SandboxMode executionMode = effectiveSandboxPolicy().mode();
        SandboxMode requestedMode = parseRequestedMode(args == null ? null : args.get("sandbox_permissions"));
        if (requestedMode != null && requestedMode.ordinal() > executionMode.ordinal()) {
            executionMode = requestedMode;
        }
        return describeProcess(command, cwd, executionMode, plan);
    }

    @Override
    public String name() {
        return "exec";
    }

    /** Returns the in-process operation state for audit/UI projection. */
    public SideEffectOperation getOperation(String operationId) {
        return operationRegistry.get(operationId);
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
        Map<String, Object> backendParam = new HashMap<>();
        backendParam.put("type", "string");
        backendParam.put("enum", new String[]{"auto", "wsl", "powershell", "cmd"});
        backendParam.put("description", "可选执行后端覆盖；不会绕过安全策略");
        properties.put("backend", backendParam);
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
        workspaceDeletions.remove();
        String command = (String) args.get("command");
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("命令参数是必需的");
        }
        if (command.length() > 10_000) {
            return "Error: command exceeds the 10000-character safety limit";
        }

        // 统一授权链（§5）：一次操作只构造一个不可变描述，只做一次决策，
        // 只可能产生一张审批卡。沙箱权限升级、命令规则、模式矩阵与目录范围
        // 都由 OperationApproval.check 一次性处理；不再有独立的
        // "完全访问"第二张卡（§3.2）。
        ExecutionPlan plan = pendingPlan.get();
        pendingPlan.remove();
        if (plan == null) {
            try {
                plan = createExecutionPlan(args);
            } catch (ExecutionPlanException e) {
                return "Error: " + e.code() + " - " + e.getMessage();
            }
        }
        String cwd = plan.originalCwd();
        SandboxMode requestedMode = parseRequestedMode(args.get("sandbox_permissions"));
        SandboxMode executionMode = effectiveSandboxPolicy().mode();
        if (requestedMode != null && requestedMode.ordinal() > executionMode.ordinal()) {
            executionMode = requestedMode;
        }
        String justification = String.valueOf(args.getOrDefault("justification", ""));
        OperationDescriptor descriptor = describeProcess(command, cwd, executionMode, plan);
        String policyError = OperationApproval.check(securityGuard, approvalService,
                approvalSessionKey.get(), executionContext.get(), descriptor,
                justification.isBlank() ? "Agent 请求执行命令：" + command : justification,
                SecretRedactor.redactCommand(command), cwd);
        if (policyError != null) return "Error: " + policyError;

        AgentExecutionContext context = executionContext.get();
        boolean externalEffect = containsExternalSideEffect(command) || containsNetworkEffect(command);
        String actor = context == null ? approvalSessionKey.get() : context.executionId();
        String rootExecutionId = context == null ? "" : context.rootExecutionId();
        SideEffectOperation candidate = SideEffectOperation.create(
                name(), actor, rootExecutionId, networkTarget(command), redactOperationAction(command), !externalEffect);
        SideEffectOperation operation = externalEffect
                ? operationRegistry.registerOrReuse(candidate) : operationRegistry.register(candidate);
        if (operation != candidate) {
            return "操作已存在，未重复执行（操作 " + operation.operationId() + "，外部状态 "
                    + operation.state().name() + "，幂等键 " + operation.idempotencyKey() + "）";
        }

        logger.info("Executing command", Map.of(
                "command", SecretRedactor.redactCommand(command),
                "cwd", SecretRedactor.redact(cwd),
                "planId", plan.planId(),
                "requestedBackend", plan.requestedBackend(),
                "selectedBackend", plan.selectedBackend().wireValue(),
                "wslDistribution", plan.wslDistribution(),
                "mappedCwd", SecretRedactor.redact(plan.mappedCwd()),
                "reason", plan.reason()));

        // 执行命令并获取结果
        WorkspaceDeletionTracker tracker = WorkspaceDeletionTracker.start(executionWorkspace.get());
        try {
            return executeCommand(plan, command, cwd, executionMode, operation);
        } catch (Exception e) {
            operation.markUnknown();
            throw new ToolException("执行命令失败: " + e.getMessage(), e);
        } finally {
            workspaceDeletions.set(tracker.finish());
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
        String isolated = executionWorkspace.get();
        if (isolated != null && !isolated.isEmpty()) return isolated;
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
    private String performSecurityChecks(String command, String cwd, SandboxMode executionMode) {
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

        // 命令规则与模式决策已在上游一次性完成；这里只保留真实的执行边界检查。
        // 旧"系统沙箱不可用则一律拒绝 exec"的全局闸门已下线（§3.2）：
        // 平台无法可靠约束路径效果时由决策层返回 SCOPE_UNVERIFIABLE，而不是静默 fail-closed。
        return guardCommand(command);
    }

    /**
     * 执行命令并捕获输出。
     * 
     * @param command 要执行的命令
     * @param cwd 工作目录
     * @return 命令输出结果
     * @throws Exception 执行失败时抛出异常
     */
    private String executeCommand(ExecutionPlan plan, String command, String cwd, SandboxMode executionMode,
                                  SideEffectOperation operation) throws Exception {
        AgentExecutionContext currentContext = executionContext.get();
        if (currentContext != null && currentContext.cancellationToken().isCancelled()) {
            operation.requestCancel();
            return "错误: 命令已取消（操作 " + operation.operationId()
                    + "，外部状态 " + operation.state().name() + "）";
        }
        // 构建进程
        Process process;
        try {
            process = buildProcess(plan, command, cwd, executionMode, operation);
        } catch (Exception failure) {
            operation.failBeforeCommit();
            throw failure;
        }
        operation.start();
        if (operation.reversible()) {
            // A local process has no remote commit receipt; completion is its
            // commit boundary, while cancellation before completion is safe
            // only after the process tree is confirmed stopped.
        } else {
            operation.beginCommit();
        }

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
                operation.requestCancel();
                process.destroyForcibly();
                break;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                finished = process.waitFor(Math.min(100, TimeUnit.NANOSECONDS.toMillis(remaining)),
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                cancelled = true;
                operation.requestCancel();
                break;
            }
        }

        // 处理超时或执行级取消。轮询等待保证取消不会被固定 timeout 阻塞。
        if (!finished) {
            try { process.getInputStream().close(); } catch (Exception ignored) { }
            try { process.getErrorStream().close(); } catch (Exception ignored) { }
            operation.requestCancel();
            boolean terminated = terminateProcessTree(process);
            if (terminated && operation.reversible()) operation.confirmCancellation();
            else operation.markCancellationUnconfirmed();
            String state = operation.state().name();
            String detail = cancelled ? "错误: 命令已取消" : "错误: 命令超时，超过 " + timeoutSeconds + " 秒";
            return detail + "（操作 " + operation.operationId() + "，外部状态 " + state + "）";
        }
        // 等待输出读取线程完成
        output.waitForThreads();

        // 构建结果
        int exitCode = process.exitValue();
        if (exitCode == 0) {
            operation.commit();
        } else if (operation.reversible()) {
            operation.failBeforeCommit();
        } else {
            operation.markUnknown();
        }
        return buildResult(output, exitCode);
    }

    /**
     * 构建命令执行进程。
     * 
     * @param command 要执行的命令
     * @param cwd 工作目录
     * @return 启动的进程对象
     * @throws Exception 启动失败时抛出异常
     */
    private Process buildProcess(ExecutionPlan plan, String command, String cwd, SandboxMode executionMode,
                                 SideEffectOperation operation) throws Exception {
        String[] shellCmd = ExecutionPlanFactory.materializeArgv(plan).toArray(String[]::new);

        // The v3 policy derives process confinement from the effective directory
        // scope and platform capability. Legacy sandboxBackend values are
        // migration data only and must not select an execution branch.
        if (executionMode != SandboxMode.DANGER_FULL_ACCESS) {
            SandboxInvocationPolicy policy = effectiveSandboxPolicy();
            try {
                shellCmd = sandboxProvider.confine(shellCmd, policy).argv();
            } catch (SandboxUnavailableException e) {
                logger.warn("System sandbox unavailable; execution denied",
                        Map.of("error", e.getMessage()));
                throw new IllegalStateException("系统级沙箱不可用，exec 已拒绝执行", e);
            }
        }

        ProcessBuilder pb = new ProcessBuilder(shellCmd);
        pb.directory(Paths.get(cwd).toFile());
        pb.redirectErrorStream(false);
        restrictExecutionEnvironment(pb.environment());
        configurePythonEnvironment(pb);
        configureNodeEnvironment(pb);
        pb.environment().put("GLADOS_OPERATION_ID", operation.operationId());
        pb.environment().put("GLADOS_IDEMPOTENCY_KEY", operation.idempotencyKey());
        pb.environment().put("GLADOS_EXECUTION_PLAN_ID", plan.planId());

        return pb.start();
    }

    /**
     * Keep command processes on an explicit, cross-platform environment contract.
     * Sensitive names win over the allowlist so a locally configured credential cannot
     * leak merely because its name also contains a generally useful prefix.
     */
    static void restrictExecutionEnvironment(Map<String, String> environment) {
        Map<String, String> retained = new HashMap<>();
        for (Map.Entry<String, String> entry : new HashMap<>(environment).entrySet()) {
            if (isAllowedExecutionEnvironmentKey(entry.getKey())) {
                retained.put(entry.getKey(), entry.getValue());
            }
        }
        environment.clear();
        environment.putAll(retained);
    }

    static boolean isAllowedExecutionEnvironmentKey(String key) {
        if (key == null || key.isBlank()) return false;
        String normalized = key.toUpperCase(java.util.Locale.ROOT);
        if (SENSITIVE_ENVIRONMENT_KEY.matcher(normalized).matches()) return false;
        if (EXECUTION_ENVIRONMENT_KEYS.contains(normalized)) return true;
        return normalized.startsWith("LC_")
                || normalized.startsWith("XDG_")
                || normalized.startsWith("NVM_")
                || normalized.startsWith("CONDA_")
                || normalized.startsWith("WSL_")
                || normalized.startsWith("GLADOS_");
    }

    /** Best-effort process-group termination followed by an explicit liveness check. */
    private static boolean terminateProcessTree(Process process) {
        ProcessHandle handle = process.toHandle();
        handle.descendants().forEach(child -> {
            child.destroy();
            if (child.isAlive()) child.destroyForcibly();
        });
        process.destroy();
        if (process.isAlive()) process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        handle.descendants().forEach(child -> {
            if (child.isAlive()) child.destroyForcibly();
        });
        return !process.isAlive() && handle.descendants().noneMatch(ProcessHandle::isAlive);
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
            return SandboxInvocationPolicy.from(securityGuard, "exec");
        }
        AgentExecutionContext context = executionContext.get();
        return context == null
                ? new SandboxInvocationPolicy(SandboxMode.DANGER_FULL_ACCESS,
                java.nio.file.Path.of(workingDir == null ? System.getProperty("user.dir") : workingDir), true, "exec", false)
                : context.toolInvocationPolicy().sandboxPolicy();
    }

    private OperationDescriptor describeProcess(String command, String cwd, SandboxMode mode) {
        return describeProcess(command, cwd, mode, null);
    }

    private OperationDescriptor describeProcess(String command, String cwd, SandboxMode mode,
                                                ExecutionPlan plan) {
        boolean network = containsNetworkEffect(command);
        boolean destructive = containsDestructiveEffect(command);
        // 命令范围是否可被平台可靠约束（§6.3）。无法证明时按"不可验证"上报，
        // 由决策层明确告知用户，而不是伪报"严格仅工作空间"。
        boolean sandboxAvailable = mode != SandboxMode.DANGER_FULL_ACCESS
                && sandboxProvider.isAvailable(mode);
        ProcessSandboxProvider.Enforcement enforcement = ProcessSandboxProvider.Enforcement.NONE;
        boolean networkConfined = false;
        if (sandboxAvailable) {
            com.zl.ai.gladosclaw.security.SandboxCapabilities caps = sandboxProvider.capabilities(mode);
            enforcement = caps.enforcement();
            networkConfined = caps.networkConfined();
        }
        boolean scopeUnverifiable = !sandboxAvailable
                && !securityGuardAllowsScope(command, cwd);
        OperationDescriptor.Risk risk = destructive
                || CommandRiskClassifier.isHighImpactOrUnknown(command)
                ? OperationDescriptor.Risk.HIGH
                : (containsShellComposition(command) ? OperationDescriptor.Risk.NORMAL
                : OperationDescriptor.Risk.SAFE);
        List<String> argv = new ArrayList<>();
        argv.add(command);
        if (plan != null) {
            argv.add("__execution_plan__");
            argv.add(plan.selectedBackend().wireValue());
            argv.addAll(ExecutionPlanFactory.materializeArgv(plan));
        }
        String identity = plan == null ? commandExecutable(command)
                : plan.selectedBackend().wireValue() + ":" + commandExecutable(command);
        String action = plan == null ? "" : "backend=" + plan.selectedBackend().wireValue()
                + ";plan=" + plan.planId() + ";reason=" + plan.reason();
        return OperationDescriptor.builder(name(), OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .action(action).path(cwd).argv(argv).executableIdentity(identity)
                .cwd(cwd).networkTargets(networkTargets(command))
                .externalSideEffect(network || containsExternalSideEffect(command))
                .scriptHash(scriptHash(command, cwd)).risk(risk).effectScope(network ? "external" : "workspace")
                .withinWorkspace(withinDeclaredWorkspace(command, cwd))
                .sandboxAvailable(sandboxAvailable).sandboxEnforcement(enforcement)
                .networkConfined(networkConfined).scopeUnverifiable(scopeUnverifiable)
                .authority(executionContext.get(), approvalSessionKey.get())
                .rootExecutionId(executionContext.get() == null ? "" : executionContext.get().rootExecutionId())
                .build();
    }

    private ExecutionPlan createExecutionPlan(Map<String, Object> args) throws ExecutionPlanException {
        String command = args == null ? "" : String.valueOf(args.getOrDefault("command", ""));
        String requested = args == null ? "auto" : String.valueOf(args.getOrDefault("backend", "auto"));
        ExecBackend requestedBackend = ExecBackend.parse(requested);
        String cwd = resolveWorkingDir(args == null ? null : (String) args.get("working_dir"));
        ExecutionEnvironmentSnapshot environment = environmentRegistry.get(cwd, false, false);
        if (!environment.windows()) {
            List<String> argv = List.of("sh", "-c", command);
            return new ExecutionPlan(java.util.UUID.randomUUID().toString(), requestedBackend.wireValue(),
                    ExecBackend.AUTO, "", argv, argv, cwd, cwd, executionWorkspace.get(),
                    StandardCharsets.UTF_8.name(), "native", java.time.Instant.now(), "NATIVE_PLATFORM");
        }
        return ExecutionPlanFactory.create(command, cwd, executionWorkspace.get() == null ? workingDir : executionWorkspace.get(),
                requestedBackend, execBackend, wslDistribution, wslWorkingDirectoryMode, environment);
    }

    /** True when the command's cwd and every literal absolute path stay inside the workspace. */
    private boolean withinDeclaredWorkspace(String command, String cwd) {
        if (securityGuard == null) return true;
        String sessionWorkspace = currentSessionWorkspace();
        if (securityGuard.isPathOutsideWorkspace(cwd, sessionWorkspace)) return false;
        return securityGuard.commandStaysWithinWorkspace(command, sessionWorkspace);
    }

    /** True when the platform can prove the command's path effects stay in scope (§6.3). */
    private boolean securityGuardAllowsScope(String command, String cwd) {
        return securityGuard == null
                || securityGuard.canConstrainCommandScope(command, cwd, currentSessionWorkspace());
    }

    /**
     * 会话当前选择的工作空间（可能为空）。desktop 允许会话中途切换工作区，
     * 命令执行的沙箱判定需要同时认默认工作空间与这个会话工作空间。
     */
    private String currentSessionWorkspace() {
        AgentExecutionContext context = executionContext.get();
        return context == null ? null : context.sessionWorkspace();
    }

    private static String commandExecutable(String command) {
        if (command == null || command.isBlank()) return "";
        String value = command.trim();
        int space = value.indexOf(' ');
        return space < 0 ? value : value.substring(0, space);
    }

    static boolean containsShellComposition(String command) {
        if (command == null || command.isBlank()) return false;
        // Quoting and escaping differ between shells; use the conservative
        // union so neither PowerShell nor POSIX substitution is overlooked.
        if (command.contains("$(") || command.indexOf('`') >= 0) return true;
        List<String> tokens = shellTokens(command);
        for (String token : tokens) {
            if (Set.of("&&", "||", ";", "|", ">", ">>", "<", "<<", "<<<", "&", "&>", "|&")
                    .contains(token)
                    || token.startsWith("$(") || token.startsWith("<(") || token.equals("`")
                    || token.matches("(?is)^(eval|source)$")) return true;
        }
        for (int i = 0; i < tokens.size(); i++) {
            if ("find".equals(tokens.get(i)) && i + 1 < tokens.size()) {
                for (int j = i + 1; j < tokens.size(); j++) {
                    if (tokens.get(j).matches("-(?:exec|execdir|delete|ok|okdir)")) return true;
                }
            }
        }
        return false;
    }

    private static boolean containsNetworkEffect(String command) {
        String lower = command == null ? "" : command.toLowerCase(java.util.Locale.ROOT);
        return lower.matches(".*\\b(curl|wget|nc|netcat|ssh|scp|ftp|npm|pnpm|yarn|pip|uv|mvn|gradle)\\b.*")
                && (lower.contains("install") || lower.contains("publish") || lower.contains("push")
                || lower.contains("fetch") || lower.contains("download") || lower.contains("curl")
                || lower.contains("wget") || lower.contains("ssh") || lower.contains("scp"));
    }

    private static boolean containsExternalSideEffect(String command) {
        String lower = command.toLowerCase(java.util.Locale.ROOT);
        return lower.matches(".*\\b(git\\s+push|npm\\s+publish|mvn\\s+deploy|docker\\s+push)\\b.*")
                || lower.contains("mail") || lower.contains("send");
    }

    private static boolean containsDestructiveEffect(String command) {
        String lower = command.toLowerCase(java.util.Locale.ROOT);
        return lower.matches(".*\\b(rm|rmdir|del|erase|git\\s+(clean|reset)|truncate)\\b.*");
    }

    static List<String> networkTargets(String command) {
        Set<String> targets = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile("(?i)\\b(https?)://([^/\\s'\"]+)")
                .matcher(command == null ? "" : command);
        while (matcher.find()) {
            try {
                String scheme = matcher.group(1).toLowerCase(java.util.Locale.ROOT);
                String authority = matcher.group(2);
                java.net.URI uri = java.net.URI.create(scheme + "://" + authority);
                String host = uri.getHost();
                if (host == null || host.isBlank()) continue;
                host = host.toLowerCase(java.util.Locale.ROOT);
                if (host.startsWith("[") && host.endsWith("]")) {
                    host = host.substring(1, host.length() - 1);
                }
                if (host.contains(":")) host = "[" + host + "]";
                int port = uri.getPort() > 0 ? uri.getPort() : ("http".equals(scheme) ? 80 : 443);
                targets.add(scheme + "://" + host + ":" + port);
            } catch (RuntimeException ignored) { }
        }
        String lower = command == null ? "" : command.toLowerCase(java.util.Locale.ROOT);
        if (targets.isEmpty()) {
            if (lower.matches(".*\\bgit\\s+push\\b.*")) targets.add("git+remote:default");
            else if (containsNetworkEffect(command)) targets.add("command+network:default");
        }
        return List.copyOf(targets);
    }

    private static String networkTarget(String command) {
        List<String> targets = networkTargets(command);
        return targets.isEmpty() ? "" : targets.get(0);
    }

    private static String redactOperationAction(String command) {
        return SecretRedactor.redactCommand(command);
    }

    /** Binds scripts, build manifests and project hooks to the capability digest. */
    static String scriptHash(String command, String cwd) {
        if (command == null || cwd == null) return "";
        Path root;
        try { root = Paths.get(cwd).toAbsolutePath().normalize(); }
        catch (RuntimeException e) { return ""; }
        Set<Path> files = new LinkedHashSet<>();
        for (String raw : shellTokens(command)) {
            String token = raw.replaceAll("^[\\\"']|[\\\"']$", "");
            String lower = token.toLowerCase(java.util.Locale.ROOT);
            if (!(lower.endsWith(".sh") || lower.endsWith(".py") || lower.endsWith(".js")
                    || lower.endsWith(".rb") || lower.endsWith(".ps1"))) continue;
            try {
                java.nio.file.Path path = Paths.get(token);
                if (!path.isAbsolute()) path = Paths.get(cwd, token);
                if (Files.isRegularFile(path)) files.add(path.toAbsolutePath().normalize());
            } catch (RuntimeException ignored) { }
        }
        for (String name : List.of("package.json", "package-lock.json", "npm-shrinkwrap.json", "pnpm-lock.yaml",
                "yarn.lock", "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
                "settings.gradle.kts", "gradle.properties", "Makefile", "makefile", "justfile",
                "Taskfile", "lefthook.yml", "lefthook.yaml", ".pre-commit-config.yaml")) {
            Path candidate = root.resolve(name);
            if (Files.isRegularFile(candidate)) files.add(candidate);
        }
        for (String directory : List.of(".githooks", ".husky")) {
            Path hookDir = root.resolve(directory);
            if (Files.isDirectory(hookDir)) {
                try (var stream = Files.walk(hookDir, 2)) {
                    stream.filter(Files::isRegularFile).forEach(files::add);
                } catch (IOException ignored) { }
            }
        }
        if (files.isEmpty()) return "";
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            files.stream().sorted(Comparator.comparing(Path::toString)).forEach(path -> {
                try {
                    Path relative = root.relativize(path);
                    digest.update(relative.toString().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) 0);
                    digest.update(Files.readAllBytes(path));
                    digest.update((byte) 0);
                } catch (IOException ignored) { }
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            return "";
        }
    }

    private static List<String> shellTokens(String command) {
        if (command == null || command.isBlank()) return List.of();
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) { current.append(c); escaped = false; continue; }
            if (c == '\\' && quote != '\'') { escaped = true; current.append(c); continue; }
            if (quote != 0) {
                current.append(c);
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '\"') { quote = c; current.append(c); continue; }
            if (Character.isWhitespace(c)) { addToken(tokens, current); continue; }
            if (";&|<>`".indexOf(c) >= 0) {
                addToken(tokens, current);
                int end = i + 1;
                while (end < command.length() && end - i < 2
                        && ";&|<>".indexOf(command.charAt(end)) >= 0) end++;
                tokens.add(command.substring(i, end));
                i = end - 1;
                continue;
            }
            current.append(c);
        }
        addToken(tokens, current);
        return tokens;
    }

    private static void addToken(List<String> tokens, StringBuilder token) {
        if (token.length() > 0) { tokens.add(token.toString()); token.setLength(0); }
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
            if (resolved.contains("/") || resolved.contains("\\")) {
                pathEntry = java.nio.file.Paths.get(resolved).toAbsolutePath().normalize()
                        .getParent().toString();
            }
        } catch (RuntimeException ignored) {
            // An invalid configured path is left to the shell to report.
        }
        if (pathEntry != null && !pathEntry.isBlank()) {
            String pathKey = environment.keySet().stream().filter(k -> k.equalsIgnoreCase("PATH"))
                    .findFirst().orElse("PATH");
            String currentPath = environment.get(pathKey);
            String separator = java.io.File.pathSeparator;
            environment.put(pathKey, pathEntry + separator
                    + (currentPath == null ? "" : currentPath));
        }
    }

    private void configureNodeEnvironment(ProcessBuilder pb) {
        String configured = nodeExecutablePath;
        if (configured == null || configured.isBlank()) return;
        String resolved = RuntimeEnvironmentDetector.resolveConfiguredExecutable(configured, "node");
        if (resolved == null) return;
        pb.environment().put("GLADOS_NODE", resolved);
        pb.environment().put("NODE", resolved);
        Path parent = Path.of(resolved).getParent();
        if (parent != null) {
            String key = pb.environment().keySet().stream().filter(k -> k.equalsIgnoreCase("PATH"))
                    .findFirst().orElse("PATH");
            pb.environment().put(key, parent + java.io.File.pathSeparator
                    + pb.environment().getOrDefault(key, ""));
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
        Thread thread = new Thread(() -> {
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
        thread.setDaemon(true);
        return thread;
    }

    /**
     * 顺序尝试多个编码解码字节数组，返回第一个不含 U+FFFD 的结果。
     * 若所有候选编码都产生乱码，使用最后一个候选（尽力而为）。
     */
    static String decodeWithDetection(byte[] raw) {
        if (raw.length >= 2 && raw[0] == (byte) 0xff && raw[1] == (byte) 0xfe) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
        }
        if (raw.length >= 2 && raw[0] == (byte) 0xfe && raw[1] == (byte) 0xff) {
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
        }
        for (String charset : CHARSET_CANDIDATES) {
            try {
                return Charset.forName(charset).newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(raw)).toString();
            } catch (CharacterCodingException ignored) { }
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
    private String guardCommand(String command) {
        if (securityGuard != null) {
            return securityGuard.checkCommand(command);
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
