package com.zl.ai.gladosclaw.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.io.IOException;

/** Approval broker for sandbox permission upgrades requested by tools. */
public final class SecurityApprovalService {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("security.approval");
    private static final ObjectMapper STATE_JSON = new ObjectMapper();
    private static final TypeReference<List<PendingSnapshot>> PENDING_STATE_TYPE = new TypeReference<>() { };
    private static final long DEFAULT_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(10);
    private static final int MAX_PENDING_PER_ROOT = 3;
    /** N-16：阈值可配置（默认沿用 3），主动暂停的 root 集合。 */
    private volatile int maxPendingPerRoot = MAX_PENDING_PER_ROOT;
    private final java.util.Set<String> pausedRoots = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, PendingApproval> pending = new ConcurrentHashMap<>();
    /** N-04：重启时崩溃在已批准/执行中的操作——"待核实"记录，不自动重放。 */
    private final ConcurrentHashMap<String, PendingApproval> pendingVerifications = new ConcurrentHashMap<>();
    /** Cards become visible to the control plane only after state persistence succeeds. */
    private final java.util.Set<String> persistedPendingIds = ConcurrentHashMap.newKeySet();
    /** In-memory grants. They deliberately do not survive a process restart. */
    private final ConcurrentHashMap<String, SandboxMode> sessionGrants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> externalAccessGrants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> sessionGrantIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> externalGrantIds = new ConcurrentHashMap<>();
    /** rootExecutionId → owning conversation session, so subagents reuse session-wide external grants (§10.1). */
    private final ConcurrentHashMap<String, String> externalGrantRoots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AuthorizationGrant> grants = new ConcurrentHashMap<>();
    /** Fine-grained grants for file/process/network capabilities. */
    private final ConcurrentHashMap<String, AuthorizationGrant> operationGrants = new ConcurrentHashMap<>();
    /** One-shot operation grants remain available until the final execution boundary consumes them. */
    private final ConcurrentHashMap<String, AuthorizationGrant> oneTimeOperationGrants = new ConcurrentHashMap<>();
    /** Concurrent requests for one capability share a single approval card. */
    private final ConcurrentHashMap<String, PendingApproval> pendingOperations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ApprovalCardSanitizer.DiffSummary> previews = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ApprovalCardSanitizer.DiffSummary> approvalPreviews = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DiffDownload> diffDownloads = new ConcurrentHashMap<>();
    @Getter
    private final ApprovalAuditLedger auditLedger = new ApprovalAuditLedger();
    private final java.util.Set<String> executionTerminals = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<ExecutionStageBudget> executionBudget = new ThreadLocal<>();
    private final Clock clock;
    private final Object pendingPersistenceLock = new Object();
    @Getter
    private volatile Path pendingPersistencePath;
    /**
     * Turn-scoped grants delegated to one root execution and its descendants.
     * They are intentionally separate from conversation/session grants.
     */
    private final ConcurrentHashMap<String, List<DelegatedFileGrant>> delegatedFileGrants = new ConcurrentHashMap<>();
    /** Independent approval wait budget; it is not coupled to model/tool budgets. */
    @Getter
    private volatile long timeoutMillis = configuredTimeoutMillis();

    /** DR-11：系统维护范围注册表（服务端生成、不可由请求体/sessionKey 伪造）。 */
    @Getter
    private final MaintenanceRegistry maintenanceRegistry = new MaintenanceRegistry();

    /** Whether the execution carries a server-registered system maintenance scope. */
    public boolean isMaintenanceExecution(AgentExecutionContext executionContext) {
        return maintenanceRegistry.lookupRoot(rootExecutionId(executionContext)) != null;
    }

    public SecurityApprovalService() {
        this(Clock.systemUTC());
    }

    public SecurityApprovalService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Configures the durable pending-card store and restores only live human waits. */
    public void setPendingPersistencePath(Path path) {
        synchronized (pendingPersistenceLock) {
            pendingPersistencePath = path == null ? null : path.toAbsolutePath().normalize();
            if (pendingPersistencePath != null) restorePendingState();
        }
    }

    public enum ApprovalScope {
        ONCE,
        SESSION,
        TURN_DELEGATED
    }

    public enum ApprovalDecision {
        DENIED,
        APPROVED_ONCE,
        APPROVED_SESSION
    }

    /** Auditable, revocable authorization package exposed to the control plane. */
    public static final class AuthorizationGrant {
        public final String grantId;
        public final String actor;
        public final String tenantId;
        public final String projectId;
        public final String sessionKey;
        public final String rootExecutionId;
        public final String resource;
        public final List<String> actions;
        public final String networkScope;
        public final long expiresAt;
        public final long budgetTokens;
        public final String policyVersion;
        public final String scope;
        public final long createdAt;
        public final String operationFingerprint;
        public final String scriptHash;
        /** DIRECTORY or COMMAND for turn-scoped range grants; EXACT otherwise. */
        public final String grantType;
        /** Stable, human-readable scope label shown in the control plane. */
        public final String capabilityScope;
        /** 权威团队归属（团队审批的授权）；主对话/非团队路径为空。 */
        public final String teamId;
        @Getter
        private volatile boolean revoked;

        private AuthorizationGrant(String actor, String tenantId, String projectId, String sessionKey, String rootExecutionId,
                                   String resource, List<String> actions, String networkScope,
                                   long expiresAt, long budgetTokens, String policyVersion, String scope,
                                   String operationFingerprint, String scriptHash, String grantType,
                                   String capabilityScope, String teamId, long createdAt) {
            this.grantId = UUID.randomUUID().toString();
            this.actor = actor == null ? "" : actor;
            this.tenantId = tenantId == null ? "" : tenantId;
            this.projectId = projectId == null ? "" : projectId;
            this.sessionKey = sessionKey == null ? "" : sessionKey;
            this.rootExecutionId = rootExecutionId == null ? "" : rootExecutionId;
            this.resource = resource == null ? "" : resource;
            this.actions = List.copyOf(actions == null ? List.of() : actions);
            this.networkScope = networkScope == null ? "" : networkScope;
            this.expiresAt = expiresAt;
            this.budgetTokens = Math.max(0, budgetTokens);
            this.policyVersion = policyVersion == null ? "approval-policy-v2" : policyVersion;
            this.scope = scope == null ? "ONCE" : scope;
            this.createdAt = createdAt;
            this.operationFingerprint = operationFingerprint == null ? "" : operationFingerprint;
            this.scriptHash = scriptHash == null ? "" : scriptHash;
            this.grantType = grantType == null ? "EXACT" : grantType;
            this.capabilityScope = capabilityScope == null ? "" : capabilityScope;
            this.teamId = teamId == null ? "" : teamId;
        }

        private void revoke() { revoked = true; }
    }

    @Getter
    private volatile String policyVersion = "approval-policy-v3";
    @Getter
    private volatile AgentSecurityConfig.ApprovalMode approvalMode =
            AgentSecurityConfig.ApprovalMode.AUTO;
    /** 安全审计 AI（可选，§8）。未注入时全部命令走人工审批。 */
    @Getter
    @Setter
    private volatile SecurityAuditAiService auditAiService;
    /** 当前生效的安全策略（由运行时在配置热更新时同步）。 */
    private volatile AgentSecurityConfig securityConfig;
    /** 当前安全守卫，用于审计阶段重算策略（只读，不执行）。 */
    private volatile SecurityGuard guardRef;
    /**
     * 审计进行中的操作（§8.4）：审计在开卡之前完成，因此这里单独暴露给 UI
     * 显示"正在安全审计"，而不是先弹人工审批再撤销。
     */
    private final ConcurrentHashMap<String, AuditInFlight> auditsInFlight = new ConcurrentHashMap<>();

    /** One audit currently waiting on the model, with authoritative execution attribution. */
    public record AuditInFlight(String operationId, String sessionKey, String toolId,
                                String summary, long startedAt,
                                String actorId, String rootExecutionId, String teamId) {
        public AuditInFlight {
            operationId = operationId == null ? "" : operationId;
            sessionKey = sessionKey == null ? "" : sessionKey;
            toolId = toolId == null ? "" : toolId;
            summary = summary == null ? "" : summary;
            actorId = actorId == null ? "" : actorId;
            rootExecutionId = rootExecutionId == null ? "" : rootExecutionId;
            teamId = teamId == null ? "" : teamId;
        }
    }

    /** Audits currently in flight, for the approval UI's "正在安全审计" state. */
    public Collection<AuditInFlight> getAuditsInFlight() {
        return List.copyOf(auditsInFlight.values());
    }
    /** 统一安全审计台账（§9）；AI 代批必须先落盘（§8.5）。 */
    @Getter
    @Setter
    private volatile SecurityAuditLedger securityAuditLedger;

    /** Stable persisted-policy identity used to invalidate grants across restarts. */
    public static String runtimePolicyVersion(int configVersion) {
        return "approval-policy-v" + Math.max(1, configVersion);
    }

    private record ApprovalResolution(boolean approved, ApprovalScope scope) {
    }

    /**
     * 审批状态机（§11.2）。终态不再接受迟到批准；策略或命令变化进入
     * {@code REVALIDATING}，不能直接消费旧票据。
     */
    public enum ApprovalStatus {
        RECEIVED, EVALUATING, AUDITING, WAITING_HUMAN, AUTHORIZED, EXECUTING,
        SUCCEEDED, FAILED, DENIED, CANCELLED, EXPIRED, REVALIDATING,
        /** N-04：重启时该操作处于已批准/执行中——结果待人工核实，不自动重放。 */
        UNVERIFIED_EXECUTION
    }

    public static final class PendingApproval {
        public final String id;
        public final String sessionKey;
        public final String permission;
        public final String justification;
        public final String command;
        public final String workingDirectory;
        public final String rootExecutionId;
        public final String requestExecutionId;
        /** 权威团队归属（团队对话执行树）；主对话/非团队路径为空。 */
        public final String teamId;
        public final boolean writeAccess;
        public final OperationDescriptor operation;
        public final ApprovalCardSanitizer.DiffSummary preview;
        public final long createdAt;
        /** Stable operation identity retained across a service restart. */
        public final String operationId;
        /** 合并后的命令规则命中（§7.1：多条命中一次审批）。 */
        public volatile List<CommandRuleMatcher.RuleHit> matchedRules = List.of();
        /** 可读的触发原因，与 reasonCode 一起展示在卡片上。 */
        public volatile String reasonDetail = "";
        /** 审计模型结论；为 null 表示未触发审计。 */
        public volatile AiAuditVerdict aiVerdict;
        /** 卡片当前状态（§11.2）；所有转换都在服务端串行化。 */
        private volatile ApprovalStatus status = ApprovalStatus.RECEIVED;

        public ApprovalStatus status() { return status; }

        /** CAS 状态转换：失败表示已有终态或并发转换，调用方不得继续。 */
        boolean transition(ApprovalStatus expected, ApprovalStatus next) {
            synchronized (this) {
                if (status != expected) return false;
                status = next;
                return true;
            }
        }

        boolean transitionTo(ApprovalStatus next) {
            synchronized (this) {
                if (isTerminal(status)) return false;
                status = next;
                return true;
            }
        }

        boolean isTerminal() { return isTerminal(status); }

        private static boolean isTerminal(ApprovalStatus value) {
            return value == ApprovalStatus.SUCCEEDED || value == ApprovalStatus.FAILED
                    || value == ApprovalStatus.DENIED || value == ApprovalStatus.CANCELLED
                    || value == ApprovalStatus.EXPIRED;
        }

        private final AtomicInteger mergedRequests = new AtomicInteger();
        private final CompletableFuture<ApprovalResolution> decision = new CompletableFuture<>();

        PendingApproval(String sessionKey, String permission, String justification,
                        String command, String workingDirectory, AgentExecutionContext executionContext,
                        boolean writeAccess, long createdAt) {
            this(sessionKey, permission, justification, command, workingDirectory,
                    executionContext, writeAccess, null, null, createdAt);
        }

        PendingApproval(String sessionKey, String permission, String justification,
                        String command, String workingDirectory, AgentExecutionContext executionContext,
                        boolean writeAccess, OperationDescriptor operation, long createdAt) {
            this(sessionKey, permission, justification, command, workingDirectory,
                    executionContext, writeAccess, operation, null, createdAt);
        }

        PendingApproval(String sessionKey, String permission, String justification,
                        String command, String workingDirectory, AgentExecutionContext executionContext,
                        boolean writeAccess, OperationDescriptor operation,
                        ApprovalCardSanitizer.DiffSummary preview, long createdAt) {
            this(UUID.randomUUID().toString(), sessionKey, permission, justification, command,
                    workingDirectory, executionContext == null ? "" : executionContext.executionId(),
                    rootExecutionId(executionContext),
                    executionContext == null ? "" : executionContext.teamId(),
                    writeAccess, operation, preview, createdAt,
                    ApprovalStatus.RECEIVED, 0);
        }

        private PendingApproval(String id, String sessionKey, String permission, String justification,
                                String command, String workingDirectory, String requestExecutionId,
                                String rootExecutionId, String teamId, boolean writeAccess,
                                OperationDescriptor operation,
                                ApprovalCardSanitizer.DiffSummary preview, long createdAt,
                                ApprovalStatus initialStatus, int mergedRequests) {
            this.id = id == null || id.isBlank() ? UUID.randomUUID().toString() : id;
            this.sessionKey = sessionKey == null ? "" : sessionKey;
            this.permission = permission;
            this.justification = ApprovalCardSanitizer.justification(
                    justification, permission, operation, command);
            this.command = ApprovalCardSanitizer.command(command);
            this.workingDirectory = workingDirectory == null ? "" : workingDirectory;
            this.rootExecutionId = rootExecutionId == null ? "" : rootExecutionId;
            this.requestExecutionId = requestExecutionId == null ? "" : requestExecutionId;
            this.teamId = teamId == null ? "" : teamId;
            this.writeAccess = writeAccess;
            this.operation = operation;
            this.preview = preview;
            this.createdAt = createdAt;
            this.operationId = operation == null ? "" : operation.fingerprint();
            this.status = initialStatus == null ? ApprovalStatus.RECEIVED : initialStatus;
            if (mergedRequests > 0) this.mergedRequests.addAndGet(mergedRequests);
        }

        public int requestCount() { return 1 + mergedRequests.get(); }

        private void mergeRequest() { mergedRequests.incrementAndGet(); }
    }

    /** Persisted approval card; no authorization grant or execution state is stored. */
    private record PendingSnapshot(
            String id, String operationId, String sessionKey, String permission, String justification,
            String command, String workingDirectory, String rootExecutionId,
            String requestExecutionId, String teamId, boolean writeAccess, OperationDescriptor operation,
            ApprovalCardSanitizer.DiffSummary preview, long createdAt, ApprovalStatus status,
            List<CommandRuleMatcher.RuleHit> matchedRules, String reasonDetail,
            AiAuditVerdict aiVerdict, int mergedRequests) {
    }

    private void restorePendingState() {
        Path path = pendingPersistencePath;
        if (path == null || !Files.exists(path)) return;
        List<PendingSnapshot> snapshots = AtomicJsonStore.readJsonOrNull(path, STATE_JSON, PENDING_STATE_TYPE);
        if (snapshots == null) {
            logger.error("Pending approval state could not be restored", Map.of("path", path.toString()));
            return;
        }
        for (PendingSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.id() == null || snapshot.id().isBlank()) continue;
            // N-04：崩溃时已批准/执行中的操作不能静默丢弃，也不能自动重放——
            // 转为"待核实"记录，保留原操作关联，供用户查询与知悉。
            if (snapshot.status() == ApprovalStatus.AUTHORIZED
                    || snapshot.status() == ApprovalStatus.EXECUTING) {
                restoreUnverifiedExecution(snapshot);
                continue;
            }
            if (snapshot.status() != ApprovalStatus.WAITING_HUMAN
                    && snapshot.status() != ApprovalStatus.EVALUATING
                    && snapshot.status() != ApprovalStatus.AUDITING) continue;
            if (now() >= snapshot.createdAt() + timeoutMillis) {
                recordAudit("expired", snapshot.id(), snapshot.operation(), "EXPIRED", "",
                        snapshot.sessionKey(), null, "pending-restore-timeout");
                continue;
            }
            PendingApproval restored = new PendingApproval(snapshot.id(), snapshot.sessionKey(),
                    snapshot.permission(), snapshot.justification(), snapshot.command(),
                    snapshot.workingDirectory(), snapshot.requestExecutionId(),
                    snapshot.rootExecutionId(), snapshot.teamId(), snapshot.writeAccess(), snapshot.operation(),
                    snapshot.preview(), snapshot.createdAt(), ApprovalStatus.WAITING_HUMAN,
                    snapshot.mergedRequests());
            restored.matchedRules = snapshot.matchedRules() == null
                    ? List.of() : List.copyOf(snapshot.matchedRules());
            restored.reasonDetail = snapshot.reasonDetail() == null ? "" : snapshot.reasonDetail();
            restored.aiVerdict = snapshot.aiVerdict();
            if (snapshot.operationId() != null && !snapshot.operationId().isBlank()
                    && !snapshot.operationId().equals(restored.operationId)) {
                logger.warn("Pending approval operation identity mismatch; skipping restore", Map.of(
                        "approvalId", restored.id));
                continue;
            }
            pending.putIfAbsent(restored.id, restored);
            persistedPendingIds.add(restored.id);
            if (restored.operation != null) {
                pendingOperations.putIfAbsent(operationGrantKey(restored.sessionKey,
                        restored.rootExecutionId, restored.operation), restored);
            }
        }
        logger.info("Pending approvals restored", Map.of(
                "count", String.valueOf(pending.size()),
                "unverifiedExecutions", String.valueOf(pendingVerifications.size())));
    }

    /** N-04：把崩溃时的 AUTHORIZED/EXECUTING tombstone 转为可查询的"待核实"记录。 */
    private void restoreUnverifiedExecution(PendingSnapshot snapshot) {
        PendingApproval restored = new PendingApproval(snapshot.id(), snapshot.sessionKey(),
                snapshot.permission(), snapshot.justification(), snapshot.command(),
                snapshot.workingDirectory(), snapshot.requestExecutionId(),
                snapshot.rootExecutionId(), snapshot.teamId(), snapshot.writeAccess(), snapshot.operation(),
                snapshot.preview(), snapshot.createdAt(), ApprovalStatus.UNVERIFIED_EXECUTION,
                snapshot.mergedRequests());
        restored.matchedRules = snapshot.matchedRules() == null
                ? List.of() : List.copyOf(snapshot.matchedRules());
        restored.reasonDetail = snapshot.reasonDetail() == null ? "" : snapshot.reasonDetail();
        if (pendingVerifications.putIfAbsent(restored.id, restored) != null) return;
        recordAudit("execution_unverified", restored.id, restored.operation,
                "NEEDS_VERIFICATION", "", restored.sessionKey, null,
                "服务重启时该操作正在执行或已批准；结果待人工核实，不会自动重放");
        logger.warn("Unverified execution restored after restart", Map.of(
                "approvalId", restored.id,
                "status", String.valueOf(snapshot.status())));
    }

    /** N-04：待核实记录（重启时崩溃在已批准/执行中的操作）。 */
    public List<PendingApproval> getPendingVerifications() {
        return List.copyOf(pendingVerifications.values());
    }

    /** 按 ID 取单条待核实记录（供 Web 层做对象级团队/actor 校验）。 */
    public PendingApproval getVerification(String id) {
        return id == null ? null : pendingVerifications.get(id);
    }

    /**
     * N-04：用户知悉一条待核实记录（不代表确认执行成功；仅解除展示与持久化 tombstone）。
     *
     * @return false 表示记录不存在
     */
    public boolean acknowledgeVerification(String id, String username) {
        return acknowledgeVerification(id, username, null);
    }

    /**
     * 带团队一致性的知悉：{@code resolverTeamId} 非空时必须等于待核实记录的权威 teamId
     * （服务端纵深防御；Web 层的成员资格校验才是权威门）。
     */
    public boolean acknowledgeVerification(String id, String username, String resolverTeamId) {
        if (id == null || id.isBlank()) return false;
        PendingApproval existing = pendingVerifications.get(id);
        if (existing == null) return false;
        String teamId = existing.teamId == null ? "" : existing.teamId;
        if (resolverTeamId != null && !resolverTeamId.isBlank() && !resolverTeamId.equals(teamId)) {
            return false;
        }
        PendingApproval removed = pendingVerifications.remove(id);
        if (removed == null) return false;
        recordAudit("verification_acknowledged", id, removed.operation, "ACKNOWLEDGED", "",
                removed.sessionKey, null, "用户已知悉该待核实执行记录：" + (username == null ? "" : username));
        persistPendingState();
        return true;
    }

    private boolean persistPendingState() {
        Path path = pendingPersistencePath;
        if (path == null) return true;
        List<PendingSnapshot> snapshots = new java.util.ArrayList<>();
        pending.values().stream()
                // Keep AUTHORIZED/EXECUTING tombstones until the waiting worker
                // removes them. Recovery only rehydrates human waits, so a crash
                // cannot turn an already approved operation into a replay.
                .filter(item -> !item.isTerminal())
                .map(this::snapshot)
                .forEach(snapshots::add);
        // N-04：待核实记录持久化保留，跨重启可查询直到用户知悉。
        pendingVerifications.values().stream().map(this::snapshot).forEach(snapshots::add);
        synchronized (pendingPersistenceLock) {
            try {
                AtomicJsonStore.write(path, STATE_JSON.writeValueAsString(snapshots));
                persistedPendingIds.clear();
                persistedPendingIds.addAll(snapshots.stream().map(PendingSnapshot::id).toList());
                return true;
            } catch (IOException | RuntimeException error) {
                logger.error("Pending approval state could not be persisted", Map.of(
                        "path", path.toString(), "error", error.getClass().getSimpleName(),
                        "message", String.valueOf(error.getMessage())));
                return false;
            }
        }
    }

    private PendingSnapshot snapshot(PendingApproval approval) {
        return new PendingSnapshot(approval.id, approval.operationId, approval.sessionKey, approval.permission,
                approval.justification, approval.command, approval.workingDirectory,
                approval.rootExecutionId, approval.requestExecutionId, approval.teamId, approval.writeAccess,
                approval.operation, approval.preview, approval.createdAt,
                approval.status(), approval.matchedRules, approval.reasonDetail, approval.aiVerdict,
                Math.max(0, approval.requestCount() - 1));
    }

    private record DiffDownload(String token, String approvalId, String actor,
                                long expiresAt, String content) {
    }

    private record DelegatedFileGrant(String grantId, String approvalId, String rootExecutionId,
                                     String approvedPath, boolean allowDescendants, boolean writeAccess,
                                     long expiresAt) {
        boolean allows(String path, boolean requestedWrite, long now) {
            if (requestedWrite && !writeAccess || now >= expiresAt) return false;
            try {
                Path requested = Path.of(path).toAbsolutePath().normalize();
                Path approved = Path.of(approvedPath);
                return allowDescendants ? requested.startsWith(approved) : requested.equals(approved);
            } catch (RuntimeException ignored) {
                return false;
            }
        }
    }

    public boolean request(String sessionKey, String permission, String justification,
                           String command, String workingDirectory) {
        ApprovalDecision result = requestDecision(sessionKey, permission, justification, command, workingDirectory);
        return result == ApprovalDecision.APPROVED_ONCE || result == ApprovalDecision.APPROVED_SESSION;
    }

    /**
     * Requests permission and returns the scope selected by the user. A session grant
     * is reused for the same session and the same or a lower sandbox level.
     */
    public ApprovalDecision requestDecision(String sessionKey, String permission, String justification,
                                            String command, String workingDirectory) {
        return requestDecision(sessionKey, null, permission, justification, command, workingDirectory, false);
    }

    /**
     * Requests an approval in the caller execution's security context. TURN_DELEGATED is
     * deliberately supported only for workspace-outside file access; process, network and
     * sensitive-command approvals remain one-shot/session-only and never flow to children.
     */
    public ApprovalDecision requestDecision(String sessionKey, AgentExecutionContext executionContext,
                                            String permission, String justification, String command,
                                            String workingDirectory, boolean writeAccess) {
        // DR-11：维护任务不获得进程执行/沙箱模式/工作区外访问等超范围能力；直接拒绝、不弹窗。
        MaintenanceScope maintenance = maintenanceRegistry.lookupRoot(rootExecutionId(executionContext));
        if (maintenance != null) {
            recordAudit("blocked_policy", null, null, "DENIED", "MAINTENANCE",
                    sessionKey, executionContext, "maintenance_scope:" + maintenance.name());
            logger.info("Maintenance permission request blocked by policy", Map.of(
                    "scope", maintenance.name(), "permission", String.valueOf(permission)));
            return ApprovalDecision.DENIED;
        }
        if (effectiveApprovalMode(executionContext) == AgentSecurityConfig.ApprovalMode.FULL_AUTO) {
            recordAudit("full_auto_allowed", null, null, "ALLOWED", "FULL_AUTO",
                    sessionKey, executionContext, permission);
            return ApprovalDecision.APPROVED_ONCE;
        }
        if (executionContext != null
                && WorkspaceAccessApproval.PERMISSION.equals(permission)
                && hasDelegatedFileGrant(executionContext, workingDirectory, writeAccess)) {
            logger.info("Reusing delegated turn approval", Map.of(
                    "permission", permission,
                    "rootExecutionId", rootExecutionId(executionContext),
                    "executionId", executionContext.executionId()));
            recordAudit("grant_reused", permission, null, "APPROVED", "TURN_DELEGATED",
                    sessionKey, executionContext, permission);
            return ApprovalDecision.APPROVED_SESSION;
        }
        SandboxMode requestedMode = parseMode(permission);
        if (WorkspaceAccessApproval.PERMISSION.equals(permission)
                && hasActiveExternalGrantForContext(normalizeSessionKey(sessionKey),
                        executionContext, writeAccess)) {
            recordAudit("grant_reused", permission, null, "APPROVED", "SESSION",
                    sessionKey, executionContext, permission);
            return ApprovalDecision.APPROVED_SESSION;
        }
        SandboxMode grantedMode = sessionGrants.get(normalizeSessionKey(sessionKey));
        if (requestedMode != null && grantedMode != null && hasActiveSessionGrant(normalizeSessionKey(sessionKey))
                && grantedMode.ordinal() >= requestedMode.ordinal()) {
            logger.debug("Reusing session security approval", Map.of(
                    "permission", permission, "sessionKey", normalizeSessionKey(sessionKey)));
            recordAudit("grant_reused", permission, null, "APPROVED", "SESSION",
                    sessionKey, executionContext, permission);
            return ApprovalDecision.APPROVED_SESSION;
        }
        PendingApproval approval = new PendingApproval(sessionKey, permission, justification,
                command, workingDirectory, executionContext, writeAccess, now());
        approval.transitionTo(ApprovalStatus.WAITING_HUMAN);
        ExecutionStageBudget budget = executionBudget.get();
        long waitTimeoutMillis = budget == null ? timeoutMillis : budget.approvalWaitTimeoutMs(timeoutMillis);
        if (waitTimeoutMillis <= 0) {
            recordAudit("expired", approval.id, null, "EXPIRED", "", sessionKey,
                    executionContext, permission);
            return ApprovalDecision.DENIED;
        }
        pending.put(approval.id, approval);
        if (!persistPendingState()) {
            pending.remove(approval.id, approval);
            persistedPendingIds.remove(approval.id);
            recordAudit("approval_persist_failed", approval.id, null, "DENIED", "",
                    sessionKey, executionContext, "PENDING_STATE_PERSIST_FAILED");
            return ApprovalDecision.DENIED;
        }
        logger.info("Security approval requested", Map.of(
                "approvalId", approval.id, "permission", permission,
                "sessionKey", approval.sessionKey));
        recordAudit("requested", approval.id, null, "PENDING", "", sessionKey,
                executionContext, permission);
        CancellationToken.Registration cancellationRegistration = executionContext == null
                ? () -> { }
                : executionContext.cancellationToken().onCancel(
                        () -> approval.decision.complete(new ApprovalResolution(false, ApprovalScope.ONCE)));
        long waitStarted = System.nanoTime();
        try {
            ApprovalResolution resolution = approval.decision.get(waitTimeoutMillis, TimeUnit.MILLISECONDS);
            if (budget != null && !budget.approvalAllowed(elapsedMillis(waitStarted))) {
                recordAudit("expired", approval.id, null, "EXPIRED", "", sessionKey,
                        executionContext, "approval-budget", elapsedMillis(waitStarted));
                return ApprovalDecision.DENIED;
            }
            if (!resolution.approved()) {
                recordAudit("denied", approval.id, null, "DENIED", resolution.scope().name(),
                        sessionKey, executionContext, permission, elapsedMillis(waitStarted));
                return ApprovalDecision.DENIED;
            }
            ApprovalScope scope = resolution.scope();
            if (scope == ApprovalScope.TURN_DELEGATED
                    && WorkspaceAccessApproval.PERMISSION.equals(permission)
                    && !approval.rootExecutionId.isBlank()) {
                addDelegatedFileGrant(approval);
                createGrant(approval, scope, approval.writeAccess
                        ? List.of("read", "write") : List.of("read"));
                recordAudit("approved", approval.id, null, "APPROVED", scope.name(),
                        sessionKey, executionContext, permission, elapsedMillis(waitStarted));
                return ApprovalDecision.APPROVED_SESSION;
            }
            if (scope == ApprovalScope.SESSION && requestedMode != null && !approval.sessionKey.isBlank()) {
                sessionGrants.merge(approval.sessionKey, requestedMode,
                        (current, requested) -> current.ordinal() >= requested.ordinal() ? current : requested);
                AuthorizationGrant grant = createGrant(approval, scope, List.of("read", "write", "execute"));
                sessionGrantIds.put(approval.sessionKey, grant.grantId);
                recordAudit("approved", approval.id, null, "APPROVED", scope.name(),
                        sessionKey, executionContext, permission, elapsedMillis(waitStarted));
                return ApprovalDecision.APPROVED_SESSION;
            }
            if (scope == ApprovalScope.SESSION && WorkspaceAccessApproval.PERMISSION.equals(permission)
                    && !approval.sessionKey.isBlank()) {
                // 记录授权覆盖的读写范围：只批过读取的会话授权不自动放行写入。
                externalAccessGrants.put(approval.sessionKey, approval.writeAccess);
                registerExternalGrantRoot(approval.sessionKey, executionContext);
                AuthorizationGrant grant = createGrant(approval, scope,
                        List.of(approval.writeAccess ? "read" : "read", approval.writeAccess ? "write" : ""));
                externalGrantIds.put(approval.sessionKey, grant.grantId);
                recordAudit("approved", approval.id, null, "APPROVED", scope.name(),
                        sessionKey, executionContext, permission, elapsedMillis(waitStarted));
                return ApprovalDecision.APPROVED_SESSION;
            }
            createGrant(approval, ApprovalScope.ONCE, approval.writeAccess
                    ? List.of("read", "write") : List.of("read"));
            recordAudit("approved", approval.id, null, "APPROVED", ApprovalScope.ONCE.name(),
                    sessionKey, executionContext, permission, elapsedMillis(waitStarted));
            return ApprovalDecision.APPROVED_ONCE;
        } catch (InterruptedException e) {
            if (budget != null) budget.approvalAllowed(elapsedMillis(waitStarted));
            Thread.currentThread().interrupt();
            recordAudit("cancelled", approval.id, null, "CANCELLED", "", sessionKey,
                    executionContext, permission, elapsedMillis(waitStarted));
            return ApprovalDecision.DENIED;
        } catch (Exception e) {
            if (budget != null) budget.approvalAllowed(elapsedMillis(waitStarted));
            recordAudit("expired", approval.id, null, "EXPIRED", "", sessionKey,
                    executionContext, permission, elapsedMillis(waitStarted));
            return ApprovalDecision.DENIED;
        } finally {
            cancellationRegistration.close();
            pending.remove(approval.id, approval);
        }
    }

    /**
     * Requests a capability using the structured operation identity. Grants made
     * here never widen a path, command, network target or script hash.
     */
    public ApprovalDecision requestOperation(String sessionKey, AgentExecutionContext executionContext,
                                             OperationDescriptor operation, String justification,
                                             String command, String workingDirectory) {
        return requestOperation(sessionKey, executionContext, operation, justification, command,
                workingDirectory, "operation", List.of(), "");
    }

    /**
     * Structured request that also carries the merged rule hits and explanation.
     *
     * <p>This is the single card entry point (§5 step 4/7): directory exception,
     * command risk, rule hits and the AI recommendation all end up on one card
     * for one {@code operationId}.</p>
     */
    public ApprovalDecision requestOperation(String sessionKey, AgentExecutionContext executionContext,
                                             OperationDescriptor operation, String justification,
                                             String command, String workingDirectory, String reasonCode,
                                             List<CommandRuleMatcher.RuleHit> matchedRules,
                                             String reasonDetail) {
        return requestOperation(sessionKey, executionContext, operation, justification, command,
                workingDirectory, reasonCode, matchedRules, reasonDetail, null);
    }

    /**
     * Full variant including an optional task summary for the security audit AI.
     *
     * <p>When the audit AI is enabled and the operation is in the confirmed
     * trigger set, the card is created first (status {@code AUDITING}) and the
     * model verdict is awaited. An ALLOW is only honoured after its record is
     * persisted (§8.5); anything else hands the same card to a human.</p>
     */
    public ApprovalDecision requestOperation(String sessionKey, AgentExecutionContext executionContext,
                                             OperationDescriptor operation, String justification,
                                             String command, String workingDirectory, String reasonCode,
                                             List<CommandRuleMatcher.RuleHit> matchedRules,
                                             String reasonDetail, String taskSummary) {
        if (operation == null) return ApprovalDecision.DENIED;
        if (executionContext != null && hasAuthority(operation)
                && !authorityMatches(executionContext, operation)) {
            recordAudit("blocked_identity", null, operation, "DENIED", "", sessionKey,
                    executionContext, "authoritative-context-mismatch");
            return ApprovalDecision.DENIED;
        }
        MaintenanceScope maintenance = maintenanceRegistry.lookupRoot(rootExecutionId(executionContext));
        if (maintenance != null) {
            // forceConfirmation 操作在维护范围内也不自动放行：维护任务非交互，
            // 落入下方 DENIED 分支 fail-closed，绝不静默执行不可逆操作。
            if (maintenance.allows(operation) && !operation.forceConfirmation()
                    && !ShellCommandParser.incomplete(operation)) {
                recordAudit("maintenance_auto_allowed", null, operation, "ALLOWED", "MAINTENANCE",
                        sessionKey, executionContext, "maintenance_scope:" + maintenance.name());
                logger.info("Maintenance operation auto-allowed", Map.of(
                        "scope", maintenance.name(), "tool", operation.toolId()));
                return ApprovalDecision.APPROVED_ONCE;
            }
            recordAudit("blocked_policy", null, operation, "DENIED", "MAINTENANCE",
                    sessionKey, executionContext, "maintenance_scope:" + maintenance.name());
            logger.info("Maintenance operation blocked by policy", Map.of(
                    "scope", maintenance.name(), "tool", operation.toolId(),
                    "kind", operation.operationKind().name()));
            return ApprovalDecision.DENIED;
        }
        // forceConfirmation 为不可逆操作，即使在 FULL_AUTO 下也必须人工确认。命令语法
        // 无法静态证明（重定向、内联 -c/-e、命令替换等）不再是例外：FULL_AUTO 是用户
        // 已完成风险揭示后的显式选择，不应因解析器的保守判断仍弹卡，见
        // ApprovalPolicyEngine 同一条件的放宽。
        if (effectiveApprovalMode(executionContext) == AgentSecurityConfig.ApprovalMode.FULL_AUTO
                && !operation.forceConfirmation()) {
            recordAudit("full_auto_allowed", operation.fingerprint(), operation,
                    "ALLOWED", "FULL_AUTO", sessionKey, executionContext, "FULL_AUTO_MODE");
            return ApprovalDecision.APPROVED_ONCE;
        }
        // 会话级「允许工作空间外访问」授权：用户已为该类别完成风险揭示并批准，
        // 同会话内后续外部文件操作不再逐次弹卡，也不必再调用审计模型
        // （与 requestDecision 的既有语义一致）。子代理回退到根执行所属会话，
        // 授权覆盖该会话派生的整棵执行树（§10.1）。删除与高危/风险未知的
        // 文件变更不在覆盖范围内，仍逐次审批；命令与网络操作本就不属于该授权。
        // forceConfirmation 操作不复用会话级授权，必须逐次人工确认。
        if (!operation.forceConfirmation()
                && isSessionExternalFileCovered(operation)
                && hasActiveExternalGrantForContext(normalizeSessionKey(sessionKey),
                        executionContext, operation.write())) {
            recordAudit("grant_reused", operation.fingerprint(), operation, "APPROVED", "SESSION",
                    sessionKey, executionContext, "session:external-file-access");
            return ApprovalDecision.APPROVED_SESSION;
        }
        AiAuditVerdict auditVerdict = null;
        SecurityAuditAiService auditService = this.auditAiService;
        AgentSecurityConfig security = this.securityConfig;
        if (auditService != null && security != null) {
            ApprovalPolicyEngine.PolicyDecision policySnapshot = new ApprovalPolicyEngine(guardRef)
                    .evaluate(operation, effectiveApprovalMode(executionContext),
                            effectiveFileAccess(executionContext), security.getCommandRules());
            // AI may recommend the command decision, but it cannot mint a
            // directory exception or claim an unverifiable scope is safe, and it
            // must never be allowed to auto-approve a sensitive path.
            boolean directoryException = "PATH_EXCEPTION_REQUIRED".equals(policySnapshot.reasonCode())
                    || "SCOPE_UNVERIFIABLE".equals(policySnapshot.reasonCode())
                    || "SENSITIVE_PATH".equals(policySnapshot.reasonCode());
            if (!directoryException && !ShellCommandParser.incomplete(operation)
                    && auditService.shouldAudit(operation, policySnapshot, security)) {
                // 审计在开卡之前完成；期间用 in-flight 记录让 UI 显示"正在安全审计"，
                // 而不是先弹人工审批再撤销（§8.4）。
                String auditKey = operation.fingerprint() + "\u001f" + normalizeSessionKey(sessionKey);
                auditsInFlight.put(auditKey, new AuditInFlight(operation.fingerprint(),
                        normalizeSessionKey(sessionKey), operation.toolId(),
                        auditSummary(operation), System.currentTimeMillis(),
                        executionContext == null ? "" : executionContext.actorId(),
                        rootExecutionId(executionContext),
                        executionContext == null ? "" : executionContext.teamId()));
                try {
                    auditVerdict = auditService.audit(operation, policySnapshot, security, taskSummary);
                } finally {
                    auditsInFlight.remove(auditKey);
                }
                // MANUAL 下用户可能看不懂要执行的命令：AI 审计结论只作为卡片上的参考
                // 意见，无论 ALLOW 还是 DENY 都仍要走下面的人工确认，不提前放行、
                // 也不记委托授权（那是给"AI 可以代替人工拍板"的模式用的）。
                boolean manualAlwaysAsksHuman = effectiveApprovalMode(executionContext)
                        == AgentSecurityConfig.ApprovalMode.MANUAL;
                if (!manualAlwaysAsksHuman && !operation.forceConfirmation()
                        && auditVerdict.allows() && !persistAiDelegation(operation, executionContext,
                        sessionKey, reasonCode, auditVerdict)) {
                    // §8.5：记录写盘失败时操作保持阻塞，绝不"稍后补日志"。
                    recordAudit("audit_persist_failed", null, operation, "DENIED", "",
                            sessionKey, executionContext, "AUDIT_PERSIST_FAILED");
                    return ApprovalDecision.DENIED;
                }
                if (!manualAlwaysAsksHuman && !operation.forceConfirmation() && auditVerdict.allows()) {
                    recordAudit("ai_approved", null, operation, "ALLOWED", "AI", sessionKey,
                            executionContext, "audit:" + String.join(",", auditVerdict.reasonCodes()));
                    return ApprovalDecision.APPROVED_ONCE;
                }
                // AI 判 ALLOW 但被 forceConfirmation 或 MANUAL 强制人工时，审计文案
                // 不能误导成"AI 要求人工"——AI 的态度其实是放行，只是模式不采信。
                recordAudit("audit_requires_human", null, operation,
                        auditVerdict.decision().name(), "AI", sessionKey, executionContext,
                        operation.forceConfirmation() ? "EXPLICIT_CONFIRMATION_REQUIRED"
                                : manualAlwaysAsksHuman && auditVerdict.allows() ? "MANUAL_MODE_ADVISORY_ONLY"
                                : auditVerdict.errorCode().isBlank()
                                ? String.join(",", auditVerdict.reasonCodes()) : auditVerdict.errorCode());
            }
        }
        String effectiveSession = normalizeSessionKey(sessionKey);
        String pendingKey = operationGrantKey(effectiveSession, executionContext, operation);
        // forceConfirmation 不可逆，跳过既有 operation grant 复用，始终重新人工确认。
        AuthorizationGrant existing = operation.forceConfirmation()
                ? null : findActiveOperationGrant(effectiveSession, executionContext, operation);
        if (existing != null) {
            logger.debug("Reusing operation approval grant", Map.of(
                    "grantId", existing.grantId, "operationFingerprint", operation.fingerprint()));
            recordAudit("grant_reused", existing.grantId, operation, "APPROVED", existing.scope,
                    sessionKey, executionContext, "grant:" + existing.grantType);
            return ApprovalDecision.APPROVED_SESSION;
        }

        PendingApproval alreadyPending = pendingOperations.get(pendingKey);
        if (alreadyPending == null && isApprovalPaused(executionContext)) {
            recordAudit("approval_paused", null, operation, "PAUSED", "",
                    sessionKey, executionContext, "pending-root-limit");
            // N-16：达阈值后主动暂停该 root 的新派发（不再只依赖逐次被动拒绝）。
            pauseDispatchIfStorm(rootExecutionId(executionContext));
            return ApprovalDecision.DENIED;
        }

        String permission = operation.risk() == OperationDescriptor.Risk.HIGH
                || operation.risk() == OperationDescriptor.Risk.CRITICAL
                ? SensitiveOperationApproval.PERMISSION : "OPERATION";
        if (!operation.withinWorkspace()) permission = WorkspaceAccessApproval.PERMISSION;
        ApprovalCardSanitizer.DiffSummary preview = previews.remove(operation.fingerprint());
        PendingApproval fresh = new PendingApproval(sessionKey, permission, justification,
                command, workingDirectory, executionContext, operation.write(), operation, preview, now());
        fresh.matchedRules = matchedRules == null ? List.of() : List.copyOf(matchedRules);
        fresh.reasonDetail = reasonDetail == null ? "" : reasonDetail;
        fresh.aiVerdict = auditVerdict;
        if (preview != null) approvalPreviews.put(fresh.id, preview);
        PendingApproval found = pendingOperations.putIfAbsent(pendingKey, fresh);
        boolean owner = found == null;
        PendingApproval approval = owner ? fresh : found;
        if (owner) {
            // 先进入评估态；需要人工时再转 WAITING_HUMAN（§11.2）。
            fresh.transitionTo(ApprovalStatus.EVALUATING);
            pending.put(fresh.id, fresh);
            logger.info("Structured security approval requested", Map.of(
                    "approvalId", fresh.id, "operationFingerprint", operation.fingerprint(),
                    "sessionKey", fresh.sessionKey));
            recordAudit("requested", fresh.id, operation, "PENDING", "", sessionKey,
                    executionContext, reasonCode == null ? "operation" : reasonCode);
            if (!persistPendingState()) {
                finishOperationPending(pendingKey, fresh);
                recordAudit("approval_persist_failed", fresh.id, operation, "DENIED", "",
                        sessionKey, executionContext, "PENDING_STATE_PERSIST_FAILED");
                return ApprovalDecision.DENIED;
            }
        } else {
            found.mergeRequest();
            recordAudit("merged", found.id, operation, "PENDING", "", sessionKey,
                    executionContext, reasonCode == null ? "pending-operation" : reasonCode);
        }

        approval.transitionTo(ApprovalStatus.WAITING_HUMAN);
        ExecutionStageBudget budget = executionBudget.get();
        long waitTimeoutMillis = budget == null ? timeoutMillis : budget.approvalWaitTimeoutMs(timeoutMillis);
        if (waitTimeoutMillis <= 0) {
            approval.transitionTo(ApprovalStatus.EXPIRED);
            recordAudit("expired", approval.id, operation, "EXPIRED", "", sessionKey,
                    executionContext, "approval-timeout");
            if (owner) finishOperationPending(pendingKey, fresh);
            return ApprovalDecision.DENIED;
        }
        CancellationToken.Registration cancellationRegistration = executionContext == null
                ? () -> { }
                : executionContext.cancellationToken().onCancel(
                        () -> approval.decision.complete(new ApprovalResolution(false, ApprovalScope.ONCE)));
        long waitStarted = System.nanoTime();
        try {
            ApprovalResolution resolution = approval.decision.get(waitTimeoutMillis, TimeUnit.MILLISECONDS);
            if (budget != null && !budget.approvalAllowed(elapsedMillis(waitStarted))) {
                approval.transitionTo(ApprovalStatus.EXPIRED);
                recordAudit("expired", approval.id, operation, "EXPIRED", "", sessionKey,
                        executionContext, "approval-budget", elapsedMillis(waitStarted));
                return ApprovalDecision.DENIED;
            }
            if (!resolution.approved()) {
                approval.transitionTo(ApprovalStatus.DENIED);
                recordAudit("denied", approval.id, operation, "DENIED", resolution.scope().name(),
                        sessionKey, executionContext, "user", elapsedMillis(waitStarted));
                return ApprovalDecision.DENIED;
            }
            approval.transitionTo(ApprovalStatus.AUTHORIZED);
            AuthorizationGrant grant = createOperationGrant(approval, resolution.scope(), operation);
            if (resolution.scope() == ApprovalScope.SESSION
                    && WorkspaceAccessApproval.PERMISSION.equals(permission)) {
                // 结构化卡片的会话级批准同样登记为会话级外部访问授权，
                // 供本会话及其派生子代理的外部文件操作复用（§10.1）。
                externalAccessGrants.put(effectiveSession, operation.write());
                if (grant != null) externalGrantIds.put(effectiveSession, grant.grantId);
                registerExternalGrantRoot(effectiveSession, executionContext);
            }
            recordAudit("approved", approval.id, operation, "APPROVED", resolution.scope().name(),
                    sessionKey, executionContext, "user:grant=" + (grant == null ? "EXACT" : grant.grantType),
                    elapsedMillis(waitStarted));
            return grant == null || resolution.scope() == ApprovalScope.ONCE
                    ? ApprovalDecision.APPROVED_ONCE : ApprovalDecision.APPROVED_SESSION;
        } catch (InterruptedException e) {
            if (budget != null) budget.approvalAllowed(elapsedMillis(waitStarted));
            Thread.currentThread().interrupt();
            approval.transitionTo(ApprovalStatus.CANCELLED);
            recordAudit("cancelled", approval.id, operation, "CANCELLED", "", sessionKey,
                    executionContext, "interrupted", elapsedMillis(waitStarted));
            return ApprovalDecision.DENIED;
        } catch (Exception e) {
            if (budget != null) budget.approvalAllowed(elapsedMillis(waitStarted));
            approval.transitionTo(ApprovalStatus.EXPIRED);
            recordAudit("expired", approval.id, operation, "EXPIRED", "", sessionKey,
                    executionContext, "approval-wait", elapsedMillis(waitStarted));
            return ApprovalDecision.DENIED;
        } finally {
            cancellationRegistration.close();
            if (owner) finishOperationPending(pendingKey, fresh);
            persistPendingState();
        }
    }

    /** One-line summary for the in-flight audit banner: the command, or the target paths. */
    private static String auditSummary(OperationDescriptor operation) {
        if (!operation.argv().isEmpty()) return operation.argv().get(0);
        return String.join(", ", operation.canonicalPaths());
    }

    /**
     * Persists an AI-delegated approval before it can be used (§8.5 / U-05).
     *
     * @return true only when the record was durably written.
     */
    private boolean persistAiDelegation(OperationDescriptor operation, AgentExecutionContext context,
                                        String sessionKey, String reasonCode, AiAuditVerdict verdict) {
        SecurityAuditLedger ledger = this.securityAuditLedger;
        if (ledger == null) {
            // 未配置审计台账时不能声称"已留痕"，因此不放行。
            logger.error("AI delegation rejected: security audit ledger is not configured", Map.of(
                    "operationId", operation.fingerprint()));
            return false;
        }
        boolean persisted = ledger.recordAiDelegation(null, operation,
                operation.actorId().isBlank() ? normalizeSessionKey(sessionKey) : operation.actorId(),
                normalizeSessionKey(sessionKey), rootExecutionId(context), verdict, policyVersion);
        if (!persisted) {
            logger.error("AI delegation record could not be persisted; operation stays blocked", Map.of(
                    "operationId", operation.fingerprint(), "reasonCode", reasonCode));
        }
        return persisted;
    }

    private static boolean authorityMatches(AgentExecutionContext context, OperationDescriptor operation) {
        return context.actorId().equals(operation.actorId())
                && context.tenantId().equals(operation.tenantId())
                && context.projectId().equals(operation.projectId())
                && (operation.sessionId().isBlank() || context.sessionId().equals(operation.sessionId()))
                && (operation.rootExecutionId().isBlank()
                || context.rootExecutionId().equals(operation.rootExecutionId()));
    }

    private static boolean hasAuthority(OperationDescriptor operation) {
        return !operation.actorId().isBlank() || !operation.tenantId().isBlank()
                || !operation.projectId().isBlank() || !operation.rootExecutionId().isBlank()
                || !operation.sessionId().isBlank();
    }

    /**
     * Rechecks the immutable capability descriptor immediately before a tool can
     * create a side effect. A one-shot approval is consumed only after this
     * check, so changing the command, project files, identity, policy or sandbox
     * between the approval card and process start cannot reuse the old decision.
     */
    public boolean revalidateOperation(String sessionKey, AgentExecutionContext executionContext,
                                       OperationDescriptor operation,
                                       ApprovalPolicyEngine.PolicyDecision policy) {
        if (operation == null || operation.hardDeny() || policy == null
                || policy.decision() == ApprovalPolicyEngine.Decision.DENY) return false;
        if (executionContext != null && hasAuthority(operation)
                && !authorityMatches(executionContext, operation)) return false;
        if (policy.decision() == ApprovalPolicyEngine.Decision.ALLOW) {
            recordAudit("execution_revalidated", operation.fingerprint(), operation, "ALLOWED", "AUTO",
                    sessionKey, executionContext, policy.reasonCode());
            return true;
        }
        String effectiveSession = normalizeSessionKey(sessionKey);
        AuthorizationGrant reusable = findActiveOperationGrant(effectiveSession, executionContext, operation);
        if (reusable != null) {
            recordAudit("execution_revalidated", reusable.grantId, operation, "APPROVED", reusable.scope,
                    sessionKey, executionContext, "grant:" + policy.reasonCode());
            return true;
        }
        long now = now();
        boolean sawStalePolicyGrant = oneTimeOperationGrants.values().stream()
                .anyMatch(grant -> !grant.isRevoked()
                        && !policyVersion.equals(grant.policyVersion)
                        && grantMatchesIgnoringPolicy(grant, effectiveSession, executionContext, operation, now));
        for (AuthorizationGrant grant : oneTimeOperationGrants.values()) {
            if (!grantMatches(grant, effectiveSession, executionContext, operation, now)) continue;
            if (oneTimeOperationGrants.remove(grant.grantId, grant)) {
                recordAudit("execution_revalidated", grant.grantId, operation, "APPROVED", grant.scope,
                        sessionKey, executionContext, "one-time:" + policy.reasonCode());
                return true;
            }
        }
        // 授权在消费前复核失败：命令/路径/策略或身份已变化（§12.2 原因码）。
        recordAudit("execution_revalidation_failed", null, operation, "DENIED", "",
                sessionKey, executionContext,
                (sawStalePolicyGrant ? "POLICY_CHANGED" : "OPERATION_CHANGED")
                        + ":grant-mismatch:" + policy.reasonCode());
        return false;
    }

    /** Range-scoped external file approval used by all file tools. */
    public ApprovalDecision requestExternalPath(String sessionKey, AgentExecutionContext executionContext,
                                                String path, boolean write, String justification,
                                                String command) {
        if (path == null || path.isBlank()) return ApprovalDecision.DENIED;
        OperationDescriptor operation = OperationDescriptor.builder(
                        "file-access", write ? OperationDescriptor.OperationKind.FILE_WRITE
                                : OperationDescriptor.OperationKind.FILE_READ)
                .path(normalizeResource(path)).read(!write).write(write)
                .withinWorkspace(false).effectScope("external")
                .risk(OperationDescriptor.Risk.NORMAL).authority(executionContext, sessionKey).build();
        return requestOperation(sessionKey, executionContext, operation, justification, command, path);
    }

    public Collection<PendingApproval> getPending() {
        if (pendingPersistencePath == null) return List.copyOf(pending.values());
        return pending.values().stream().filter(item -> persistedPendingIds.contains(item.id)).toList();
    }

    /** Returns the number of distinct pending cards for a root execution. */
    public int pendingCountForRoot(String rootExecutionId) {
        String root = normalizeSessionKey(rootExecutionId);
        if (root.isBlank()) return 0;
        return (int) pending.values().stream()
                .filter(item -> root.equals(item.rootExecutionId))
                .count();
    }

    public boolean isApprovalPaused(String rootExecutionId) {
        String root = normalizeSessionKey(rootExecutionId);
        if (!root.isBlank() && pausedRoots.contains(root)) return true;
        return pendingCountForRoot(rootExecutionId) >= maxPendingPerRoot();
    }

    public boolean isApprovalPaused(AgentExecutionContext context) {
        return context != null && isApprovalPaused(rootExecutionId(context));
    }

    /** N-16：阈值可由配置覆盖（默认 3），有界到 [1, 100]。 */
    public int maxPendingPerRoot() {
        return Math.max(1, Math.min(100, maxPendingPerRoot));
    }

    public void setMaxPendingPerRoot(int value) {
        this.maxPendingPerRoot = Math.max(1, Math.min(100, value));
    }

    /**
     * N-16：主动暂停某个 root 的新派发——已开卡不受影响，仅阻止新卡，
     * 直到 {@link #resumeDispatch(String)} 显式解除（用户"保持/调整范围/停止"后重开）。
     */
    public boolean pauseDispatch(String rootExecutionId, String reason) {
        String root = normalizeSessionKey(rootExecutionId);
        if (root.isBlank()) return false;
        pausedRoots.add(root);
        recordAudit("dispatch_paused", null, null, "PAUSED", "", root, null,
                reason == null || reason.isBlank() ? "user-requested" : reason);
        logger.warn("Approval dispatch paused for root", Map.of("root", root,
                "reason", reason == null ? "" : reason));
        return true;
    }

    /** N-16：解除主动暂停；返回 false 表示该 root 并未处于主动暂停。 */
    public boolean resumeDispatch(String rootExecutionId) {
        String root = normalizeSessionKey(rootExecutionId);
        if (root.isBlank() || !pausedRoots.remove(root)) return false;
        recordAudit("dispatch_resumed", null, null, "RESUMED", "", root, null, "user-resumed");
        return true;
    }

    /** N-16：当前处于主动暂停的 root 列表（供汇总面板展示）。 */
    public List<String> pausedDispatchRoots() {
        return List.copyOf(pausedRoots);
    }

    /** N-16：达到阈值后主动暂停该 root 的新派发（被动拒绝之外的第二道止损）。 */
    private void pauseDispatchIfStorm(String rootExecutionId) {
        String root = normalizeSessionKey(rootExecutionId);
        if (root.isBlank()) return;
        if (pendingCountForRoot(root) >= maxPendingPerRoot() && pausedRoots.add(root)) {
            recordAudit("dispatch_paused", null, null, "PAUSED", "", root, null,
                    "threshold-reached");
            logger.warn("Approval dispatch auto-paused at threshold", Map.of(
                    "root", root, "threshold", String.valueOf(maxPendingPerRoot())));
        }
    }

    /**
     * Returns whether the approval card may be delegated to the current root
     * execution tree. The API projection and resolveAs share this rule so a
     * forged TURN_DELEGATED request cannot widen the grant.
     */
    public boolean isTurnDelegationAllowed(PendingApproval approval) {
        if (approval == null || approval.rootExecutionId == null || approval.rootExecutionId.isBlank()
                || (!WorkspaceAccessApproval.PERMISSION.equals(approval.permission)
                && !"OPERATION".equals(approval.permission))) return false;
        OperationDescriptor operation = approval.operation;
        // Legacy external-path requests predate structured descriptors and
        // already carry the narrow path/write scope in requestDecision().
        if (operation == null) return WorkspaceAccessApproval.PERMISSION.equals(approval.permission);
        if (operation.delete() || operation.externalSideEffect()
                || !operation.networkTargets().isEmpty()
                || operation.risk() == OperationDescriptor.Risk.HIGH
                || operation.risk() == OperationDescriptor.Risk.CRITICAL) return false;
        if (operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION) {
            if (ShellCommandParser.incomplete(operation)) return false;
            return CommandCapabilityClassifier.isReadOnlyInspection(operation)
                    || (operation.risk() == OperationDescriptor.Risk.SAFE
                    && operation.withinWorkspace() && operation.sandboxAvailable());
        }
        return true;
    }

    /** Registers a presentation-only diff immediately before requesting approval. */
    public void registerPreview(OperationDescriptor operation, ApprovalCardSanitizer.DiffSummary preview) {
        if (operation != null && preview != null) previews.put(operation.fingerprint(), preview);
    }

    public String createDiffDownload(String approvalId, String actor) {
        ApprovalCardSanitizer.DiffSummary preview = approvalId == null ? null : approvalPreviews.get(approvalId);
        if (preview == null || preview.fullDiff().isEmpty()) return null;
        String token = UUID.randomUUID().toString();
        diffDownloads.put(token, new DiffDownload(token, approvalId, actor == null ? "" : actor,
                now() + TimeUnit.MINUTES.toMillis(10), preview.fullDiff()));
        return token;
    }

    public String consumeDiffDownload(String token, String actor) {
        DiffDownload download = token == null ? null : diffDownloads.get(token);
        if (download == null || now() >= download.expiresAt()
                || !download.actor().equals(actor == null ? "" : actor)) {
            if (download != null && now() >= download.expiresAt()) diffDownloads.remove(token, download);
            return null;
        }
        return download.content();
    }

    public Collection<AuthorizationGrant> getGrants() {
        return List.copyOf(grants.values());
    }

    public void setAuditPersistencePath(Path path) {
        auditLedger.setPersistencePath(path);
    }

    /** Records an automatic policy decision without opening an approval card. */
    public void recordAutoAllowed(String sessionKey, AgentExecutionContext context,
                                  OperationDescriptor operation,
                                  ApprovalPolicyEngine.PolicyDecision policy) {
        if (operation == null || policy == null) return;
        boolean fullAuto = policy.effectiveMode() == AgentSecurityConfig.ApprovalMode.FULL_AUTO;
        recordAudit(fullAuto ? "full_auto_allowed" : "auto_allowed", operation.fingerprint(), operation,
                "ALLOWED", fullAuto ? "FULL_AUTO" : "AUTO",
                sessionKey, context, policy.reasonCode());
    }

    /** Audit hooks shared by the final tool execution boundary. */
    public void recordExecutionStarted(OperationDescriptor operation, String attemptId,
                                       String sessionKey, AgentExecutionContext context) {
        if (operation == null) return;
        recordExecutionAudit("execution_started", attemptId, operation, "STARTED", "",
                sessionKey, context, "execution-boundary", null, "", 0L);
    }

    /** N-03：结构化执行终态——取消/超时/结果未知/后置拒绝不得伪装成普通成败。 */
    public enum ExecutionTerminalState { SUCCEEDED, FAILED, CANCELLED, TIMEOUT, POST_DENIED, UNKNOWN }

    /** Records the single terminal result for one execution attempt. */
    public void recordExecutionFinished(OperationDescriptor operation, String attemptId,
                                        String sessionKey, AgentExecutionContext context,
                                        boolean success, Integer exitCode, String reason,
                                        long durationMs) {
        recordExecutionFinished(operation, attemptId, sessionKey, context,
                success ? ExecutionTerminalState.SUCCEEDED : ExecutionTerminalState.FAILED,
                exitCode, reason, durationMs);
    }

    /** Structured variant: cancellation, timeout, unknown and post-hook denial are distinct. */
    public void recordExecutionFinished(OperationDescriptor operation, String attemptId,
                                        String sessionKey, AgentExecutionContext context,
                                        ExecutionTerminalState state, Integer exitCode, String reason,
                                        long durationMs) {
        if (operation == null) return;
        // 去重集合为进程内尽力而为的幂等键：有界清理，防止长期运行单调膨胀。
        if (executionTerminals.size() > 50_000) executionTerminals.clear();
        String key = operation.fingerprint() + "\u001f" + (attemptId == null ? "" : attemptId);
        if (!executionTerminals.add(key)) return;
        ExecutionTerminalState terminal = state == null ? ExecutionTerminalState.UNKNOWN : state;
        String decision = switch (terminal) {
            case SUCCEEDED -> "SUCCEEDED";
            case FAILED -> "FAILED";
            case CANCELLED -> "CANCELLED";
            case TIMEOUT -> "TIMEOUT";
            // 后置 Hook 拒绝：工具副作用已发生、输出被拒——与普通失败分开表达。
            case POST_DENIED -> "EXECUTED_POST_DENIED";
            case UNKNOWN -> "UNKNOWN";
        };
        recordExecutionAudit("execution_finished", attemptId, operation, decision, "",
                sessionKey, context, reason == null ? "" : reason, exitCode,
                resultSummary(reason), durationMs);
    }

    private void recordExecutionAudit(String eventType, String attemptId, OperationDescriptor operation,
                                      String decision, String scope, String sessionKey,
                                      AgentExecutionContext context, String reason, Integer exitCode,
                                      String resultSummary, long durationMs) {
        String actor = operation.actorId().isBlank()
                ? normalizeSessionKey(sessionKey) : operation.actorId();
        String root = context == null ? operation.rootExecutionId() : rootExecutionId(context);
        auditLedger.record(new ApprovalAuditLedger.ApprovalAuditEvent(
                now(), eventType, attemptId, operation.fingerprint(), operation.toolId(),
                operation.operationKind().name(), decision, effectiveApprovalMode(context).name(), policyVersion,
                actor, normalizeSessionKey(sessionKey), root, reason, scope,
                operation.sandboxAvailable(), operation.requiredActions(), 0L,
                exitCode, resultSummary, durationMs, context == null ? "" : context.teamId()));
    }

    private static String resultSummary(String reason) {
        return ApprovalCardSanitizer.text(SecretRedactor.redact(reason == null ? "" : reason), 512);
    }

    public void recordExecutionStarted(String toolId, String sessionKey,
                                       AgentExecutionContext context) {
        OperationDescriptor operation = OperationDescriptor.builder(toolId,
                        OperationDescriptor.OperationKind.UNKNOWN)
                .authority(context, sessionKey).build();
        recordExecutionStarted(operation, toolId, sessionKey, context);
    }

    public void recordExecutionBlocked(String toolId, String sessionKey,
                                       AgentExecutionContext context, String reason) {
        OperationDescriptor operation = OperationDescriptor.builder(toolId,
                        OperationDescriptor.OperationKind.UNKNOWN)
                .authority(context, sessionKey).build();
        recordAudit("execution_blocked", toolId, operation, "BLOCKED", "",
                sessionKey, context, reason == null ? "policy" : reason);
    }

    public void recordPostApprovalFailure(String toolId, String sessionKey,
                                          AgentExecutionContext context, String reason) {
        OperationDescriptor operation = OperationDescriptor.builder(toolId,
                        OperationDescriptor.OperationKind.UNKNOWN)
                .authority(context, sessionKey).build();
        recordAudit("post_approval_failure", toolId, operation, "FAILED", "",
                sessionKey, context, reason == null ? "execution" : reason);
    }

    /** 按 ID 取单条待审批（供 Web 层做对象级团队/actor 校验，不暴露内部集合）。 */
    public PendingApproval getPending(String approvalId) {
        return approvalId == null ? null : pending.get(approvalId);
    }

    /** 按 ID 取单条授权（供 Web 层做对象级团队/actor 校验）。 */
    public AuthorizationGrant getGrant(String grantId) {
        return grantId == null ? null : grants.get(grantId);
    }

    /** 带团队/actor 一致性的授权撤销：服务端纵深防御，Web 层仍是成员资格门。 */
    public boolean revokeGrantAuthorized(String grantId, String resolverActor, String resolverTeamId) {
        AuthorizationGrant grant = grantId == null ? null : grants.get(grantId);
        if (grant == null || grant.isRevoked()) return false;
        String teamId = grant.teamId == null ? "" : grant.teamId;
        if (resolverTeamId != null && !resolverTeamId.isBlank() && !resolverTeamId.equals(teamId)) {
            return false;
        }
        return revokeGrant(grantId);
    }

    public boolean revokeGrant(String grantId) {
        AuthorizationGrant grant = grantId == null ? null : grants.get(grantId);
        if (grant == null || grant.isRevoked()) return false;
        grant.revoke();
        recordAudit("revoked", grant.grantId, null, "REVOKED", grant.scope,
                grant.sessionKey, null, "grant-revoked");
        if (grant.sessionKey != null) {
            if (sessionGrantIds.remove(grant.sessionKey, grant.grantId)) {
                sessionGrants.remove(grant.sessionKey);
            }
            if (externalGrantIds.remove(grant.sessionKey, grant.grantId)) {
                externalAccessGrants.remove(grant.sessionKey);
                externalGrantRoots.values().removeIf(grant.sessionKey::equals);
            }
        }
        if (!grant.rootExecutionId.isBlank()) delegatedFileGrants.remove(grant.rootExecutionId);
        operationGrants.remove(grant.grantId, grant);
        oneTimeOperationGrants.remove(grant.grantId, grant);
        return true;
    }

    public void setPolicyVersion(String policyVersion) {
        if (policyVersion != null && !policyVersion.isBlank()) {
            String next = policyVersion.trim();
            if (!next.equals(this.policyVersion)) {
                grants.values().stream()
                        .filter(grant -> !next.equals(grant.policyVersion))
                        .forEach(grant -> {
                            grant.revoke();
                            recordAudit("revoked", grant.grantId, null, "REVOKED", grant.scope,
                                    grant.sessionKey, null, "policy-version");
                });
                operationGrants.clear();
                oneTimeOperationGrants.clear();
                sessionGrants.clear();
                externalAccessGrants.clear();
                externalGrantRoots.clear();
            }
            this.policyVersion = next;
        }
    }

    /** 热更新审批模式；模式收紧（自动化降低）时立即撤销全部旧授权（§13）。 */
    public void setApprovalMode(AgentSecurityConfig.ApprovalMode approvalMode) {
        AgentSecurityConfig.ApprovalMode next = approvalMode == null
                ? AgentSecurityConfig.ApprovalMode.AUTO : approvalMode;
        if (automationRank(next) < automationRank(this.approvalMode)) {
            grants.values().forEach(grant -> {
                if (!grant.isRevoked()) {
                    grant.revoke();
                    recordAudit("revoked", grant.grantId, null, "REVOKED", grant.scope,
                            grant.sessionKey, null, "mode-tightened");
                }
            });
            operationGrants.clear();
            oneTimeOperationGrants.clear();
            sessionGrants.clear();
            externalAccessGrants.clear();
            externalGrantRoots.clear();
        }
        this.approvalMode = next;
    }

    /** Returns the immutable per-turn mode when one is attached to the execution. */
    private AgentSecurityConfig.ApprovalMode effectiveApprovalMode(AgentExecutionContext context) {
        if (context != null && context.toolInvocationPolicy() != null
                && !context.toolInvocationPolicy().approvalPolicyVersion().isBlank()
                && context.toolInvocationPolicy().approvalMode() != null) {
            return context.toolInvocationPolicy().approvalMode();
        }
        return approvalMode;
    }

    private AgentSecurityConfig.FileAccessScope effectiveFileAccess(AgentExecutionContext context) {
        if (context != null && context.toolInvocationPolicy() != null
                && !context.toolInvocationPolicy().approvalPolicyVersion().isBlank()
                && context.toolInvocationPolicy().fileAccess() != null) {
            return context.toolInvocationPolicy().fileAccess();
        }
        return securityConfig == null ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY
                : securityConfig.getFileAccess();
    }

    /** Whether an audit model is configured, so the UI can show the audit wait state. */
    public boolean isAuditConfigured() {
        SecurityAuditAiService service = this.auditAiService;
        return service != null && service.isConfigured();
    }

    /**
     * Merges a request security override (already parsed to enums) onto the
     * environment base policy. {@code null} mode/scope keep the base value.
     */
    public static ToolInvocationPolicy applySecuritySelection(ToolInvocationPolicy base,
            AgentSecurityConfig.ApprovalMode mode, AgentSecurityConfig.FileAccessScope scope) {
        if (mode == null && scope == null) return base;
        return new ToolInvocationPolicy(base.allowedTools(), base.deniedTools(), base.networkAllowed(),
                base.processAllowed(), base.sandboxPolicy(),
                mode == null ? base.approvalMode() : mode,
                scope == null ? base.fileAccess() : scope,
                base.approvalPolicyVersion(), base.channelSecurity());
    }

    /**
     * Builds the environment base tool-invocation policy used to construct a
     * per-message team turn context. Mirrors the base policy captured by the
     * main chat path ({@code ProviderManager.applyProvider}) so team members
     * derive the same approval mode / file scope defaults.
     */
    public ToolInvocationPolicy buildBasePolicy(String workspace) {
        AgentSecurityConfig security = this.securityConfig;
        AgentSecurityConfig.ApprovalMode mode = approvalMode;
        AgentSecurityConfig.FileAccessScope scope = security == null
                ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY : security.getFileAccess();
        boolean networkAllowed = true;
        SandboxMode sandboxMode = security == null
                ? SandboxMode.WORKSPACE_WRITE : security.getEffectiveSandboxMode();
        SandboxInvocationPolicy sandbox = new SandboxInvocationPolicy(sandboxMode,
                java.nio.file.Path.of(workspace == null ? "" : workspace), networkAllowed, "agent", false);
        return new ToolInvocationPolicy(java.util.Set.of(), java.util.Set.of(), networkAllowed, true,
                sandbox, mode, scope, policyVersion);
    }

    /**
     * 入队时固化的请求级安全快照元数据键（TS-02）。旧队列消息缺这些键时，
     * 消费端 {@link #policyFromSnapshot} 返回 null 并回退到现行为（活配置重推）。
     * 其中 {@code securityApprovalMode}/{@code securityFileAccess} 与请求覆盖复用同一键。
     */
    public static final String META_POLICY_VERSION = "securityPolicyVersion";
    public static final String META_APPROVAL_MODE = "securityApprovalMode";
    public static final String META_FILE_ACCESS = "securityFileAccess";
    public static final String META_NETWORK_ALLOWED = "securityNetworkAllowed";
    public static final String META_PROCESS_ALLOWED = "securityProcessAllowed";
    public static final String META_SANDBOX_MODE = "securitySandboxMode";
    public static final String META_ROOT_EXECUTION_ID = "rootExecutionId";

    /** 入队时把环境基础策略序列化为保留元数据键（不含请求覆盖，覆盖由调用方叠加）。 */
    public Map<String, String> snapshotPolicy(String workspace) {
        ToolInvocationPolicy policy = buildBasePolicy(workspace);
        Map<String, String> snapshot = new java.util.HashMap<>();
        snapshot.put(META_POLICY_VERSION, policy.approvalPolicyVersion());
        snapshot.put(META_APPROVAL_MODE, policy.approvalMode().name());
        snapshot.put(META_FILE_ACCESS, policy.fileAccess().name());
        snapshot.put(META_NETWORK_ALLOWED, Boolean.toString(policy.networkAllowed()));
        snapshot.put(META_PROCESS_ALLOWED, Boolean.toString(policy.processAllowed()));
        snapshot.put(META_SANDBOX_MODE, policy.sandboxPolicy().mode().name());
        return snapshot;
    }

    /** 从入队时快照重建有效策略；快照缺失/非法返回 null（调用方回退现行为）。 */
    public ToolInvocationPolicy policyFromSnapshot(String workspace, Map<String, String> snapshot) {
        if (snapshot == null) return null;
        String version = snapshot.get(META_POLICY_VERSION);
        if (version == null || version.isBlank()) return null;
        try {
            AgentSecurityConfig.ApprovalMode mode = enumOr(
                    snapshot.get(META_APPROVAL_MODE), AgentSecurityConfig.ApprovalMode.AUTO);
            AgentSecurityConfig.FileAccessScope scope = enumOr(
                    snapshot.get(META_FILE_ACCESS), AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
            boolean networkAllowed = !"false".equalsIgnoreCase(snapshot.get(META_NETWORK_ALLOWED));
            boolean processAllowed = !"false".equalsIgnoreCase(snapshot.get(META_PROCESS_ALLOWED));
            SandboxMode sandboxMode = enumOr(snapshot.get(META_SANDBOX_MODE), SandboxMode.WORKSPACE_WRITE);
            SandboxInvocationPolicy sandbox = new SandboxInvocationPolicy(sandboxMode,
                    java.nio.file.Path.of(workspace == null ? "" : workspace), networkAllowed, "agent", false);
            return new ToolInvocationPolicy(java.util.Set.of(), java.util.Set.of(), networkAllowed, processAllowed,
                    sandbox, mode, scope, version);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Enum<E>> E enumOr(String name, E fallback) {
        if (name == null || name.isBlank()) return fallback;
        try {
            Class<E> type = (Class<E>) fallback.getDeclaringClass();
            return Enum.valueOf(type, name.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return fallback;
        }
    }

    /** Keeps the audit stage in sync with the live security policy (hot reload, §13). */
    public void setSecurityConfig(AgentSecurityConfig securityConfig, SecurityGuard guard) {
        this.securityConfig = securityConfig;
        this.guardRef = guard;
    }

    private static int automationRank(AgentSecurityConfig.ApprovalMode mode) {
        return switch (mode == null ? AgentSecurityConfig.ApprovalMode.AUTO : mode) {
            case MANUAL -> 0;
            case AUTO -> 1;
            case FULL_AUTO -> 2;
        };
    }

    /** Configures the approval wait independently from execution and tool timeouts. */
    public void setTimeoutMillis(long timeoutMillis) {
        if (timeoutMillis <= 0) throw new IllegalArgumentException("approval timeout must be positive");
        this.timeoutMillis = Math.min(TimeUnit.HOURS.toMillis(24), timeoutMillis);
    }

    /** Binds a task's approval budget to the current tool worker thread. */
    public Runnable bindExecutionBudget(ExecutionStageBudget budget) {
        ExecutionStageBudget previous = executionBudget.get();
        if (budget == null) executionBudget.remove(); else executionBudget.set(budget);
        return () -> {
            if (previous == null) executionBudget.remove(); else executionBudget.set(previous);
        };
    }

    public boolean resolve(String approvalId, boolean approved) {
        return resolve(approvalId, approved, ApprovalScope.ONCE);
    }

    public boolean resolve(String approvalId, boolean approved, ApprovalScope scope) {
        return resolveAs(approvalId, approved, scope, "compatibility", policyVersion);
    }

    /** Resolves only a live request under the current policy and authenticated actor. */
    public boolean resolveAs(String approvalId, boolean approved, ApprovalScope scope,
                             String resolverActor, String expectedPolicyVersion) {
        return resolveAs(approvalId, approved, scope, resolverActor, expectedPolicyVersion, null);
    }

    /**
     * 带团队一致性的解析：{@code resolverTeamId} 非空时必须等于审批的权威 teamId
     * （服务端纵深防御；Web 层的成员资格校验才是权威门）。空团队审批按现有语义处理。
     */
    public boolean resolveAs(String approvalId, boolean approved, ApprovalScope scope,
                             String resolverActor, String expectedPolicyVersion, String resolverTeamId) {
        PendingApproval approval = pending.get(approvalId);
        if (approval == null) return false;
        if (expectedPolicyVersion != null && !expectedPolicyVersion.isBlank()
                && !policyVersion.equals(expectedPolicyVersion)) return false;
        if (resolverActor == null || resolverActor.isBlank()) return false;
        if (resolverTeamId != null && !resolverTeamId.isBlank()
                && !resolverTeamId.equals(approval.teamId == null ? "" : approval.teamId)) return false;
        if (scope == null) scope = ApprovalScope.ONCE;
        if (scope == ApprovalScope.SESSION && approval.operation != null
                && (approval.operation.risk() == OperationDescriptor.Risk.HIGH
                || approval.operation.risk() == OperationDescriptor.Risk.CRITICAL
                || approval.operation.delete() || approval.operation.externalSideEffect()
                || "production".equalsIgnoreCase(approval.operation.effectScope())
                || "host".equalsIgnoreCase(approval.operation.effectScope()))) {
            scope = ApprovalScope.ONCE;
        }
        if (scope == ApprovalScope.TURN_DELEGATED
                && !WorkspaceAccessApproval.PERMISSION.equals(approval.permission)
                && !"OPERATION".equals(approval.permission)) {
            // Legacy permission types remain one-shot; structured capabilities may
            // be explicitly delegated with their exact operation fingerprint.
            scope = ApprovalScope.ONCE;
        }
        if (scope == ApprovalScope.TURN_DELEGATED && !isTurnDelegationAllowed(approval)) {
            scope = ApprovalScope.ONCE;
        }
        if (approval.isTerminal()) return false;
        boolean resolved = approval.decision.complete(new ApprovalResolution(approved, scope));
        if (resolved) {
            approval.transitionTo(approved ? ApprovalStatus.AUTHORIZED : ApprovalStatus.DENIED);
            persistPendingState();
            logger.info("Security approval resolved", Map.of(
                    "approvalId", approvalId, "approved", approved, "scope", approved ? scope.name() : "DENIED"));
        }
        return resolved;
    }

    /** Removes all in-memory grants for a conversation. */
    public void revokeSession(String sessionKey) {
        if (sessionKey != null) {
            sessionGrants.remove(sessionKey);
            externalAccessGrants.remove(sessionKey);
            externalGrantRoots.values().removeIf(sessionKey::equals);
            String sessionGrant = sessionGrantIds.remove(sessionKey);
            String externalGrant = externalGrantIds.remove(sessionKey);
            if (sessionGrant != null && grants.containsKey(sessionGrant)) grants.get(sessionGrant).revoke();
            if (externalGrant != null && grants.containsKey(externalGrant)) grants.get(externalGrant).revoke();
            grants.values().stream().filter(grant -> sessionKey.equals(grant.sessionKey))
                    .forEach(grant -> {
                        grant.revoke();
                        operationGrants.remove(grant.grantId, grant);
                    });
        }
    }

    /** Revokes all delegable grants belonging to a completed/cancelled root execution. */
    public void revokeExecutionTree(String rootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return;
        delegatedFileGrants.remove(rootExecutionId);
        pending.values().stream()
                .filter(approval -> rootExecutionId.equals(approval.rootExecutionId))
                .forEach(approval -> {
                    approval.decision.complete(new ApprovalResolution(false, ApprovalScope.ONCE));
                    pending.remove(approval.id, approval);
                    pendingOperations.entrySet().removeIf(entry -> entry.getValue() == approval);
                    recordAudit("cancelled", approval.id, approval.operation, "CANCELLED", "",
                            approval.sessionKey, null, "execution-tree-revoked");
                });
        grants.values().stream().filter(grant -> rootExecutionId.equals(grant.rootExecutionId))
                .forEach(grant -> {
                    grant.revoke();
                    operationGrants.remove(grant.grantId, grant);
                    oneTimeOperationGrants.remove(grant.grantId, grant);
                });
        logger.debug("Revoked delegated turn approvals", Map.of("rootExecutionId", rootExecutionId));
    }

    private AuthorizationGrant createGrant(PendingApproval approval, ApprovalScope scope, List<String> actions) {
        List<String> normalizedActions = actions.stream().filter(action -> action != null && !action.isBlank()).distinct().toList();
        AuthorizationGrant grant = new AuthorizationGrant(
                approval.sessionKey, "", "", approval.sessionKey, approval.rootExecutionId,
                normalizeResource(approval.workingDirectory), normalizedActions, "",
                now() + grantTtlMillis(scope), 0,
                policyVersion, scope.name(), "", "", "EXACT", "", approval.teamId, now());
        grants.put(grant.grantId, grant);
        return grant;
    }

    private AuthorizationGrant createOperationGrant(PendingApproval approval, ApprovalScope scope,
                                                    OperationDescriptor operation) {
        List<String> actions = operation.requiredActions();
        String grantType = rangeGrantType(scope, operation);
        String resource = grantResource(operation, grantType);
        String capabilityScope = capabilityScope(operation, grantType);
        AuthorizationGrant grant = new AuthorizationGrant(
                operation.actorId(), operation.tenantId(), operation.projectId(),
                approval.sessionKey, approval.rootExecutionId,
                resource, actions,
                String.join("\n", operation.networkTargets()),
                now() + grantTtlMillis(scope), 0,
                policyVersion, scope.name(), scope == ApprovalScope.SESSION
                        ? operation.authorizationFingerprint() : operation.fingerprint(),
                operation.scriptHash(), grantType, capabilityScope, approval.teamId, now());
        grants.put(grant.grantId, grant);
        if (scope == ApprovalScope.ONCE) oneTimeOperationGrants.put(grant.grantId, grant);
        else operationGrants.put(grant.grantId, grant);
        return grant;
    }

    /** Same checks as {@link #grantMatches} but ignoring the policy version. */
    private boolean grantMatchesIgnoringPolicy(AuthorizationGrant grant, String sessionKey,
                                               AgentExecutionContext context,
                                               OperationDescriptor operation, long now) {
        if (grant == null || grant.isRevoked() || grant.expiresAt <= now
                || !sessionMatches(grant, sessionKey, context)
                || !operation.actorId().equals(grant.actor)
                || !operation.tenantId().equals(grant.tenantId)
                || !operation.projectId().equals(grant.projectId)
                || !operation.scriptHash().equals(grant.scriptHash)
                || !grant.actions.containsAll(operation.requiredActions())) return false;
        return scopeMatches(grant, operation);
    }

    private boolean grantMatches(AuthorizationGrant grant, String sessionKey,
                                 AgentExecutionContext context, OperationDescriptor operation, long now) {
        if (grant == null || grant.isRevoked() || grant.expiresAt <= now
                || !policyVersion.equals(grant.policyVersion)
                || !sessionMatches(grant, sessionKey, context)
                || !operation.actorId().equals(grant.actor)
                || !operation.tenantId().equals(grant.tenantId)
                || !operation.projectId().equals(grant.projectId)
                || !operation.scriptHash().equals(grant.scriptHash)
                || !grant.actions.containsAll(operation.requiredActions())) return false;
        if (!scopeMatches(grant, operation)) return false;
        return !ApprovalScope.TURN_DELEGATED.name().equals(grant.scope)
                || (!rootExecutionId(context).isBlank()
                && rootExecutionId(context).equals(grant.rootExecutionId));
    }

    private AuthorizationGrant findActiveOperationGrant(String sessionKey,
                                                        AgentExecutionContext context,
                                                        OperationDescriptor operation) {
        long now = now();
        String root = rootExecutionId(context);
        for (AuthorizationGrant grant : operationGrants.values()) {
            if (grant.isRevoked() || grant.expiresAt <= now || !policyVersion.equals(grant.policyVersion)
                    || !sessionMatches(grant, sessionKey, context)
                    || !operation.actorId().equals(grant.actor)
                    || !operation.tenantId().equals(grant.tenantId)
                    || !operation.projectId().equals(grant.projectId)
                    || !operation.scriptHash().equals(grant.scriptHash)
                    || !grant.actions.containsAll(operation.requiredActions())) continue;
            if (!scopeMatches(grant, operation)) continue;
            if (ApprovalScope.TURN_DELEGATED.name().equals(grant.scope)) {
                if (!root.isBlank() && root.equals(grant.rootExecutionId)) return grant;
            } else if (ApprovalScope.SESSION.name().equals(grant.scope)) {
                return grant;
            }
        }
        return null;
    }

    private static boolean resourceWithinGrant(String resource, List<String> requestedPaths) {
        if (resource == null || resource.isBlank() || requestedPaths == null || requestedPaths.size() != 1) return false;
        try {
            Path approved = Path.of(resource).toAbsolutePath().normalize();
            Path requested = Path.of(requestedPaths.get(0)).toAbsolutePath().normalize();
            if (approved.equals(requested)) return true;
            if (Files.isDirectory(approved) && requested.startsWith(approved)) return true;
            // 反向包含：用户批准的是某个文件，而本次操作是它所在目录内的
            // 同一范围操作时，按最小范围语义复用（不扩大到目录之外）。
            Path requestedParent = requested.getParent();
            return requestedParent != null && requestedParent.equals(approved);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean scopeMatches(AuthorizationGrant grant, OperationDescriptor operation) {
        String fingerprint = ApprovalScope.SESSION.name().equals(grant.scope)
                ? operation.authorizationFingerprint() : operation.fingerprint();
        if (fingerprint.equals(grant.operationFingerprint)) return true;
        if ("DIRECTORY".equals(grant.grantType)) {
            if (operation.withinWorkspace()
                    || (operation.operationKind() != OperationDescriptor.OperationKind.FILE_READ
                    && operation.operationKind() != OperationDescriptor.OperationKind.DIRECTORY_LIST
                    && operation.operationKind() != OperationDescriptor.OperationKind.FILE_WRITE
                    && operation.operationKind() != OperationDescriptor.OperationKind.FILE_EDIT)) {
                return false;
            }
            return resourceWithinGrant(grant.resource, operation.canonicalPaths())
                    && operation.requiredActions().stream().allMatch(grant.actions::contains);
        }
        // Command grants are deliberately restricted to the exact command class
        // captured at approval time. This is a reusable scope, not an executable
        // name allowlist that could silently widen to arbitrary arguments.
        return "COMMAND".equals(grant.grantType)
                && commandCapabilityScope(operation).equals(grant.capabilityScope)
                && operation.requiredActions().stream().allMatch(grant.actions::contains);
    }

    private static boolean sessionMatches(AuthorizationGrant grant, String sessionKey,
                                          AgentExecutionContext context) {
        if (!ApprovalScope.TURN_DELEGATED.name().equals(grant.scope)) {
            return sessionKey.equals(grant.sessionKey);
        }
        // §10.1：子代理继承父任务的有效授权。委派授权绑定整棵执行树
        // （rootExecutionId），因此父任务批准后子代理复用同一决策，不再弹窗；
        // 跨用户/跨团队绝不共享（actor/tenant/project 在授权匹配时已校验）。
        String root = rootExecutionId(context);
        return !root.isBlank() && root.equals(grant.rootExecutionId);
    }

    private static String rangeGrantType(ApprovalScope scope, OperationDescriptor operation) {
        if (scope != ApprovalScope.TURN_DELEGATED || operation == null) return "EXACT";
        if (!operation.withinWorkspace()
                && (operation.operationKind() == OperationDescriptor.OperationKind.FILE_READ
                || operation.operationKind() == OperationDescriptor.OperationKind.DIRECTORY_LIST
                || operation.operationKind() == OperationDescriptor.OperationKind.FILE_WRITE
                || operation.operationKind() == OperationDescriptor.OperationKind.FILE_EDIT)
                && operation.canonicalPaths().size() == 1) return "DIRECTORY";
        if (operation.operationKind() == OperationDescriptor.OperationKind.PROCESS_EXECUTION
                && !ShellCommandParser.incomplete(operation)
                && operation.withinWorkspace() && !operation.externalSideEffect()
                && operation.networkTargets().isEmpty()
                && (CommandCapabilityClassifier.isReadOnlyInspection(operation)
                || (operation.sandboxAvailable() && operation.risk() == OperationDescriptor.Risk.SAFE))) {
            return "COMMAND";
        }
        return "EXACT";
    }

    private static String grantResource(OperationDescriptor operation, String grantType) {
        if ("COMMAND".equals(grantType)) return normalizeResource(operation.cwd());
        if (!operation.canonicalPaths().isEmpty()) return normalizeResource(operation.canonicalPaths().get(0));
        return "";
    }

    private static String capabilityScope(OperationDescriptor operation, String grantType) {
        return "COMMAND".equals(grantType) ? commandCapabilityScope(operation)
                : "DIRECTORY".equals(grantType)
                ? (operation.write() ? "TURN_READ_WRITE" : "TURN_READ") : "";
    }

    private static String commandCapabilityScope(OperationDescriptor operation) {
        String inspectionScope = CommandCapabilityClassifier.capabilityScope(operation);
        if (!inspectionScope.isBlank()) return inspectionScope;
        return String.join("\u001f", normalizeResource(operation.cwd()), operation.executableIdentity(),
                operation.scriptHash(), Boolean.toString(operation.sandboxAvailable()));
    }

    private static String operationGrantKey(String sessionKey, AgentExecutionContext context,
                                            OperationDescriptor operation) {
        return operationGrantKey(sessionKey, rootExecutionId(context), operation);
    }

    private static String operationGrantKey(String sessionKey, String root, OperationDescriptor operation) {
        String inspectionScope = CommandCapabilityClassifier.capabilityScope(operation);
        String operationKey = inspectionScope.isBlank() ? operation.fingerprint() : "range:" + inspectionScope;
        return (root.isBlank() ? sessionKey : "root:" + root) + "\u001f" + operationKey;
    }

    private void finishOperationPending(String key, PendingApproval approval) {
        pending.remove(approval.id, approval);
        persistedPendingIds.remove(approval.id);
        pendingOperations.remove(key, approval);
        persistPendingState();
    }

    private static long grantTtlMillis(ApprovalScope scope) {
        return scope == ApprovalScope.TURN_DELEGATED
                ? TimeUnit.HOURS.toMillis(2) : TimeUnit.HOURS.toMillis(8);
    }

    private long now() {
        return clock.millis();
    }

    private boolean hasActiveSessionGrant(String sessionKey) {
        String id = sessionGrantIds.get(sessionKey);
        AuthorizationGrant grant = id == null ? null : grants.get(id);
        if (grant == null || grant.isRevoked() || grant.expiresAt <= now()) {
            if (id != null) revokeGrant(id);
            return false;
        }
        return true;
    }

    private boolean hasActiveExternalGrant(String sessionKey) {
        String id = externalGrantIds.get(sessionKey);
        AuthorizationGrant grant = id == null ? null : grants.get(id);
        if (grant == null || grant.isRevoked() || grant.expiresAt <= now()) {
            if (id != null) revokeGrant(id);
            return false;
        }
        return true;
    }

    /** Session-wide external grant that also covers write access, not just reads. */
    private boolean hasActiveExternalGrant(String sessionKey, boolean write) {
        if (write) {
            Boolean writeGranted = externalAccessGrants.get(sessionKey);
            if (writeGranted == null || !writeGranted) return false;
        }
        return hasActiveExternalGrant(sessionKey);
    }

    /**
     * Session-wide external grant lookup with subagent inheritance (§10.1): a
     * subagent first checks its own session key, then falls back to the
     * conversation session that owns its root execution. The grant therefore
     * covers the whole execution tree derived from the approving conversation.
     */
    private boolean hasActiveExternalGrantForContext(String sessionKey, AgentExecutionContext context,
                                                     boolean write) {
        if (hasActiveExternalGrant(sessionKey, write)) return true;
        String root = rootExecutionId(context);
        if (root.isBlank()) return false;
        String ownerSession = externalGrantRoots.get(root);
        return ownerSession != null && !ownerSession.equals(sessionKey)
                && hasActiveExternalGrant(ownerSession, write);
    }

    /** Registers which conversation session granted a root execution's external access. */
    private void registerExternalGrantRoot(String sessionKey, AgentExecutionContext context) {
        String root = rootExecutionId(context);
        if (!root.isBlank()) externalGrantRoots.put(root, sessionKey);
    }

    /**
     * Whether a session-wide external file grant may stand in for a per-operation
     * card. Covers plain external reads and writes/edits; deletes and high or
     * unknown-risk file changes keep their per-operation approval, and scope that
     * cannot be verified is never covered by a class-level grant.
     */
    private static boolean isSessionExternalFileCovered(OperationDescriptor operation) {
        OperationDescriptor.OperationKind kind = operation.operationKind();
        return (kind == OperationDescriptor.OperationKind.FILE_READ
                || kind == OperationDescriptor.OperationKind.FILE_WRITE
                || kind == OperationDescriptor.OperationKind.FILE_EDIT)
                && !operation.delete()
                && operation.risk() != OperationDescriptor.Risk.HIGH
                && operation.risk() != OperationDescriptor.Risk.CRITICAL
                && operation.risk() != OperationDescriptor.Risk.UNKNOWN
                && !operation.scopeUnverifiable();
    }

    private static String normalizeResource(String value) {
        if (value == null || value.isBlank()) return "";
        try { return Path.of(value).toAbsolutePath().normalize().toString(); }
        catch (RuntimeException ignored) { return ""; }
    }

    private boolean hasDelegatedFileGrant(AgentExecutionContext context, String path, boolean writeAccess) {
        String rootId = rootExecutionId(context);
        if (rootId.isBlank() || path == null || path.isBlank()) return false;
        List<DelegatedFileGrant> grants = delegatedFileGrants.get(rootId);
        if (grants == null) return false;
        boolean allowed = false;
        List<DelegatedFileGrant> live = new ArrayList<>();
        for (DelegatedFileGrant grant : grants) {
            if (grant.expiresAt > now()) {
                live.add(grant);
                allowed |= grant.allows(path, writeAccess, now());
            }
        }
        if (live.size() != grants.size()) delegatedFileGrants.put(rootId, List.copyOf(live));
        return allowed;
    }

    private void addDelegatedFileGrant(PendingApproval approval) {
        Path requested;
        try {
            requested = Path.of(approval.workingDirectory).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return;
        }
        boolean descendants = Files.isDirectory(requested);
        DelegatedFileGrant grant = new DelegatedFileGrant(UUID.randomUUID().toString(), approval.id,
                approval.rootExecutionId, requested.toString(), descendants, approval.writeAccess,
                now() + timeoutMillis);
        delegatedFileGrants.compute(approval.rootExecutionId, (ignored, existing) -> {
            List<DelegatedFileGrant> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
            next.add(grant);
            return List.copyOf(next);
        });
        logger.info("Delegated turn approval created", Map.of(
                "approvalId", approval.id, "rootExecutionId", approval.rootExecutionId,
                "path", requested.toString(), "write", String.valueOf(approval.writeAccess)));
    }

    private static String rootExecutionId(AgentExecutionContext context) {
        if (context == null) return "";
        return normalizeSessionKey(context.rootExecutionId());
    }

    private static String normalizeSessionKey(String sessionKey) {
        return sessionKey == null ? "" : sessionKey;
    }

    private static long configuredTimeoutMillis() {
        long minutes = Long.getLong("glados.security.approval.timeout.minutes",
                TimeUnit.MILLISECONDS.toMinutes(DEFAULT_TIMEOUT_MILLIS));
        return TimeUnit.MINUTES.toMillis(Math.max(1L, Math.min(1440L, minutes)));
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0, System.nanoTime() - startedNanos));
    }

    private void recordAudit(String eventType, String approvalId, OperationDescriptor operation,
                             String decision, String scope, String sessionKey,
                             AgentExecutionContext context, String matchedRule) {
        recordAudit(eventType, approvalId, operation, decision, scope, sessionKey,
                context, matchedRule, 0L);
    }

    private void recordAudit(String eventType, String approvalId, OperationDescriptor operation,
                             String decision, String scope, String sessionKey,
                             AgentExecutionContext context, String matchedRule, long waitMs) {
        String operationId = operation == null ? "" : operation.fingerprint();
        String actor = operation != null && !operation.actorId().isBlank()
                ? operation.actorId() : normalizeSessionKey(sessionKey);
        String auditRoot = context == null && operation != null ? operation.rootExecutionId() : rootExecutionId(context);
        auditLedger.record(new ApprovalAuditLedger.ApprovalAuditEvent(
                now(), eventType, approvalId, operationId,
                operation == null ? "" : operation.toolId(),
                operation == null ? "" : operation.operationKind().name(), decision,
                effectiveApprovalMode(context).name(), policyVersion, actor, normalizeSessionKey(sessionKey), auditRoot,
                matchedRule, scope, operation != null && operation.sandboxAvailable(),
                operation == null ? List.of() : operation.requiredActions(), waitMs,
                null, "", 0L,
                context == null ? "" : context.teamId()));
    }

    private static SandboxMode parseMode(String permission) {
        if (permission == null) return null;
        try {
            return SandboxMode.valueOf(permission);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
