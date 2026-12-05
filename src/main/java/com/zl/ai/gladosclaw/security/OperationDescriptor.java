package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;

/**
 * Structured description of one capability request.
 *
 * <p>The policy layer deliberately consumes this object instead of matching a
 * free-form tool prompt.  A descriptor is safe to use as a grant key because
 * it contains the normalized resource, command, script and network scope.</p>
 *
 * <p>{@code action} is the tool-declared operation (for example {@code list} or
 * {@code install} for the {@code skills} tool).  A registration-time capability
 * only says what a tool broadly does; the same tool can be read-only for one
 * action and network-plus-write for another.  The action therefore participates
 * in the fingerprint, otherwise a SESSION grant obtained for a low-risk action
 * would be reused for a high-risk one.</p>
 */
public record OperationDescriptor(
        String toolId,
        String action,
        OperationKind operationKind,
        List<String> canonicalPaths,
        boolean read,
        boolean write,
        boolean delete,
        List<String> argv,
        String executableIdentity,
        String cwd,
        List<String> networkTargets,
        boolean externalSideEffect,
        String scriptHash,
        Risk risk,
        String effectScope,
        boolean withinWorkspace,
        boolean sandboxAvailable,
        boolean scopeUnverifiable,
        boolean networkConfined,
        ProcessSandboxProvider.Enforcement sandboxEnforcement,
        boolean hardDeny,
        HardDenyReason hardDenyReason,
        /**
         * 不可逆操作（文档删除、来源替换）：无论审批模式，都必须由人工确认。
         * 不参与授权指纹的"降低门槛"逻辑，只作为策略引擎的强制 ASK 依据。
         */
        boolean forceConfirmation,
        String actorId,
        String tenantId,
        String projectId,
        String rootExecutionId,
        String sessionId) {

    public OperationDescriptor {
        toolId = blankToDefault(toolId, "unknown-tool");
        action = blankToDefault(action, "");
        operationKind = operationKind == null ? OperationKind.UNKNOWN : operationKind;
        hardDenyReason = hardDenyReason == null ? HardDenyReason.INTEGRITY : hardDenyReason;
        hardDeny = hardDeny || hardDenyReason != HardDenyReason.INTEGRITY;
        canonicalPaths = immutable(canonicalPaths);
        argv = immutable(argv);
        networkTargets = immutable(networkTargets);
        executableIdentity = blankToDefault(executableIdentity, "");
        cwd = blankToDefault(cwd, "");
        scriptHash = blankToDefault(scriptHash, "");
        risk = risk == null ? Risk.UNKNOWN : risk;
        effectScope = blankToDefault(effectScope, "workspace");
        // 平台无法可靠约束该操作的路径效果时，必须显式标记（§6.3），
        // 不得伪报"严格仅工作空间"。
        scopeUnverifiable = scopeUnverifiable || (operationKind == OperationKind.PROCESS_EXECUTION
                && !sandboxAvailable && !withinWorkspace);
        sandboxEnforcement = sandboxEnforcement == null
                ? (sandboxAvailable ? ProcessSandboxProvider.Enforcement.PARTIAL : ProcessSandboxProvider.Enforcement.NONE)
                : sandboxEnforcement;
        actorId = blankToDefault(actorId, "");
        tenantId = blankToDefault(tenantId, "");
        projectId = blankToDefault(projectId, "");
        rootExecutionId = blankToDefault(rootExecutionId, "");
        sessionId = blankToDefault(sessionId, "");
    }

    /** Compact constructor for policy tests and integrations. */
    public OperationDescriptor(String toolId, OperationKind operationKind,
                               Collection<String> canonicalPaths,
                               boolean read, boolean write, boolean delete,
                               Collection<String> argv, String executableIdentity,
                               String cwd, Collection<String> networkTargets,
                               boolean externalSideEffect, String scriptHash,
                               Risk risk, String effectScope,
                               boolean withinWorkspace, boolean sandboxAvailable,
                               boolean hardDeny) {
        this(toolId, "", operationKind, list(canonicalPaths), read, write, delete,
                list(argv), executableIdentity, cwd, list(networkTargets),
                externalSideEffect, scriptHash, risk, effectScope,
                withinWorkspace, sandboxAvailable, false, false, ProcessSandboxProvider.Enforcement.PARTIAL,
                hardDeny, HardDenyReason.INTEGRITY, false, "", "", "", "", "");
    }

    public static Builder builder(String toolId, OperationKind kind) {
        return new Builder(toolId, kind);
    }

    /** Stable, non-secret key used to match an operation grant. */
    public String fingerprint() {
        return fingerprint(true);
    }

    /**
     * Stable capability key for a SESSION grant. A session grant survives turn
     * rotation, so the root execution id is deliberately excluded while the
     * authenticated session identity remains part of the key.
     */
    public String authorizationFingerprint() {
        return fingerprint(false);
    }

    private String fingerprint(boolean includeRootExecution) {
        String material = String.join("\u001f",
                toolId, action, operationKind.name(), String.join("\u001e", canonicalPaths),
                Boolean.toString(read), Boolean.toString(write), Boolean.toString(delete),
                String.join("\u001e", argv), executableIdentity, cwd,
                String.join("\u001e", networkTargets), Boolean.toString(externalSideEffect),
                scriptHash, risk.name(), effectScope, Boolean.toString(withinWorkspace),
                Boolean.toString(sandboxAvailable), Boolean.toString(scopeUnverifiable),
                Boolean.toString(hardDeny), Boolean.toString(forceConfirmation),
                actorId, tenantId, projectId, includeRootExecution ? rootExecutionId : "", sessionId);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    public List<String> requiredActions() {
        List<String> actions = new ArrayList<>();
        if (read) actions.add("read");
        if (write) actions.add("write");
        if (delete) actions.add("delete");
        if (operationKind == OperationKind.TASK_CONTROL) actions.add("control");
        if (operationKind == OperationKind.PROCESS_EXECUTION) actions.add("execute");
        if (!networkTargets.isEmpty()) actions.add("network");
        return List.copyOf(actions);
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static List<String> immutable(Collection<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        return values.stream().filter(value -> value != null && !value.isBlank()).toList();
    }

    private static List<String> list(Collection<String> values) {
        return values == null ? List.of() : new ArrayList<>(values);
    }

    public enum OperationKind {
        FILE_READ, FILE_WRITE, FILE_EDIT, DIRECTORY_LIST,
        PROCESS_EXECUTION, NETWORK_REQUEST, TASK_CONTROL, UNKNOWN
    }

    public enum Risk {
        SAFE, NORMAL, HIGH, CRITICAL, UNKNOWN
    }

    public enum HardDenyReason { INTEGRITY, PATH_UNRESOLVABLE, UNSUPPORTED_UNC }

    public static final class Builder {
        private final String toolId;
        private final OperationKind operationKind;
        private String action = "";
        private List<String> paths = List.of();
        private boolean read;
        private boolean write;
        private boolean delete;
        private List<String> argv = List.of();
        private String executableIdentity = "";
        private String cwd = "";
        private List<String> networkTargets = List.of();
        private boolean externalSideEffect;
        private String scriptHash = "";
        private Risk risk = Risk.UNKNOWN;
        private String effectScope = "workspace";
        private boolean withinWorkspace = true;
        private boolean sandboxAvailable;
        private boolean scopeUnverifiable;
        private boolean networkConfined;
        private ProcessSandboxProvider.Enforcement sandboxEnforcement = ProcessSandboxProvider.Enforcement.PARTIAL;
        private boolean hardDeny;
        private HardDenyReason hardDenyReason = HardDenyReason.INTEGRITY;
        private boolean forceConfirmation;
        private String actorId = "";
        private String tenantId = "";
        private String projectId = "";
        private String rootExecutionId = "";
        private String sessionId = "";

        private Builder(String toolId, OperationKind operationKind) {
            this.toolId = toolId;
            this.operationKind = operationKind;
        }

        public Builder action(String value) { action = value == null ? "" : value; return this; }
        public Builder paths(Collection<String> value) { paths = list(value); return this; }
        public Builder path(String value) { paths = value == null ? List.of() : List.of(value); return this; }
        public Builder read(boolean value) { read = value; return this; }
        public Builder write(boolean value) { write = value; return this; }
        public Builder delete(boolean value) { delete = value; return this; }
        public Builder argv(Collection<String> value) { argv = list(value); return this; }
        public Builder executableIdentity(String value) { executableIdentity = value; return this; }
        public Builder cwd(String value) { cwd = value; return this; }
        public Builder networkTargets(Collection<String> value) { networkTargets = list(value); return this; }
        public Builder externalSideEffect(boolean value) { externalSideEffect = value; return this; }
        public Builder scriptHash(String value) { scriptHash = value; return this; }
        public Builder risk(Risk value) { risk = value; return this; }
        public Builder effectScope(String value) { effectScope = value; return this; }
        public Builder withinWorkspace(boolean value) { withinWorkspace = value; return this; }
        public Builder sandboxAvailable(boolean value) { sandboxAvailable = value; return this; }
        public Builder scopeUnverifiable(boolean value) { scopeUnverifiable = value; return this; }
        public Builder networkConfined(boolean value) { networkConfined = value; return this; }
        public Builder sandboxEnforcement(ProcessSandboxProvider.Enforcement value) {
            sandboxEnforcement = value == null ? ProcessSandboxProvider.Enforcement.NONE : value; return this;
        }
        public Builder hardDeny(boolean value) { hardDeny = value; return this; }
        public Builder hardDenyReason(HardDenyReason value) { hardDenyReason = value; return this; }
        /** 标记不可逆操作：策略引擎必须在 FULL_AUTO 快捷放行之前返回 ASK。 */
        public Builder forceConfirmation(boolean value) { forceConfirmation = value; return this; }
        public Builder actorId(String value) { actorId = value; return this; }
        public Builder tenantId(String value) { tenantId = value; return this; }
        public Builder projectId(String value) { projectId = value; return this; }
        public Builder rootExecutionId(String value) { rootExecutionId = value; return this; }
        public Builder sessionId(String value) { sessionId = value; return this; }

        /** Copies server-owned identity; tool arguments are never consulted. */
        public Builder authority(AgentExecutionContext context, String sessionKey) {
            if (context == null) return this;
            actorId = context.actorId();
            tenantId = context.tenantId();
            projectId = context.projectId();
            rootExecutionId = context.rootExecutionId();
            sessionId = context.sessionId().isBlank() ? sessionKey : context.sessionId();
            return this;
        }

        public OperationDescriptor build() {
            return new OperationDescriptor(toolId, action, operationKind, paths, read, write, delete,
                    argv, executableIdentity, cwd, networkTargets, externalSideEffect,
                    scriptHash, risk, effectScope, withinWorkspace, sandboxAvailable,
                    scopeUnverifiable, networkConfined, sandboxEnforcement, hardDeny, hardDenyReason, forceConfirmation,
                    actorId, tenantId, projectId, rootExecutionId, sessionId);
        }
    }
}
