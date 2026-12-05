package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.tools.ToolCapability;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves one tool invocation into the operation it will actually perform.
 *
 * <p>A registration-time {@link ToolCapability} only says what a tool broadly
 * does.  {@code skills} is declared as a single {@code orchestration + EXTERNAL}
 * capability, yet {@code {"action":"list"}} reads a local directory and
 * {@code {"action":"install"}} fetches a remote archive and writes it to disk.
 * Deciding from the tool name alone therefore either over-asks for harmless
 * reads or under-asks for network-plus-write actions.</p>
 *
 * <p>Resolution is deliberately ordered so that the trust boundary is checked
 * <em>before</em> any per-action knowledge is applied:</p>
 * <ol>
 *   <li><b>Tool identity.</b> Only tools owned by {@link ToolRegistry#CORE_OWNER}
 *       whose name does not carry the {@code mcp_} prefix may use the built-in
 *       action table.  A third-party plugin or MCP server does not inherit
 *       read-only treatment just because it picked a name that collides with a
 *       built-in tool.</li>
 *   <li><b>Effective action.</b> {@code action} → {@code operation} → {@code mode},
 *       then the tool's documented default.  All three parameter names exist in
 *       the built-in tools.</li>
 *   <li><b>Resource normalization.</b> The action decides which arguments become
 *       canonical paths, network targets or argv, and whether the result still
 *       lies inside the workspace.</li>
 *   <li><b>Conservative fallback.</b> Unknown action, untrusted identity or
 *       unusable arguments produce {@link OperationDescriptor.OperationKind#UNKNOWN},
 *       which the policy layer turns into an explicit approval request.  A
 *       failure to classify is never a silent read-only pass.</li>
 * </ol>
 */
public final class ToolOperationCapabilityResolver {

    /** The built-in action table produced a fully classified operation. */
    public static final String REASON_ACTION_RESOLVED = "ACTION_RESOLVED";
    /** The tool has no action table entry; the registration capability was used verbatim. */
    public static final String REASON_REGISTRATION_FALLBACK = "REGISTRATION_FALLBACK";
    /** The tool identity is not trusted to use the built-in action table. */
    public static final String REASON_UNTRUSTED_OWNER = "UNTRUSTED_TOOL_OWNER";
    /** The tool has an action table entry but no usable action was supplied. */
    public static final String REASON_ACTION_MISSING = "ACTION_MISSING";
    /** The supplied action is not one this tool implements. */
    public static final String REASON_ACTION_UNKNOWN = "ACTION_UNKNOWN";

    /** Resolved operation plus the evidence that produced it. */
    public record ResolvedOperation(OperationDescriptor descriptor, String matchedAction, String reasonCode) {
        public ResolvedOperation {
            matchedAction = matchedAction == null ? "" : matchedAction;
            reasonCode = reasonCode == null ? "" : reasonCode;
        }

        /**
         * True when the result came from the built-in action table rather than
         * the coarse registration-time capability.
         */
        public boolean actionResolved() {
            return REASON_ACTION_RESOLVED.equals(reasonCode);
        }
    }

    /**
     * Resolves one invocation.
     *
     * @param toolName   registered tool name
     * @param args       arguments <em>after</em> hook input transforms, i.e. what will execute
     * @param registry   registry used for tool identity and the fallback capability
     * @param context    execution snapshot; supplies actor/tenant/root-execution identity
     * @param sessionKey authenticated session key
     * @param workspace  effective workspace used to resolve relative paths (session
     *                    workspace when the user switched it, otherwise the default
     *                    workspace), or blank when unknown
     */
    public ResolvedOperation resolve(String toolName, Map<String, Object> args, ToolRegistry registry,
                                     AgentExecutionContext context, String sessionKey, String workspace) {
        return resolve(toolName, args, registry, context, sessionKey, workspace, workspace);
    }

    /**
     * @param workspace        effective workspace used to resolve relative paths (see
     *                         {@link #resolve(String, Map, ToolRegistry, AgentExecutionContext, String, String)})
     * @param defaultWorkspace the process default workspace; a path under either this
     *                         or {@code workspace} counts as within scope (desktop users
     *                         may switch the session workspace away from the default one
     *                         mid-conversation without losing access to it)
     */
    public ResolvedOperation resolve(String toolName, Map<String, Object> args, ToolRegistry registry,
                                     AgentExecutionContext context, String sessionKey, String workspace,
                                     String defaultWorkspace) {
        String name = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        ToolCapability capability = registry == null ? ToolCapability.unknown() : registry.capabilityOf(toolName);
        boolean trusted = registry != null
                && ToolRegistry.CORE_OWNER.equals(registry.ownerOf(toolName))
                && !name.startsWith("mcp_");
        if (!trusted) {
            return conservative(toolName, capability, context, sessionKey, REASON_UNTRUSTED_OWNER);
        }

        String declared = effectiveAction(args);
        String action = declared == null ? defaultAction(name) : declared;
        boolean tabled = hasActionTable(name);
        // 无动作参数的工具（message / web_fetch / rate_agent 等）用空动作进表，
        // 由各自的表项决定语义；它们不该被当成"动作缺失"而一律转人工。
        OperationDescriptor descriptor = tabled || action != null
                ? describe(name, action == null ? "" : action, args, context, sessionKey, workspace)
                : null;
        if (descriptor == null) {
            if (!tabled) {
                return registrationFallback(toolName, capability, context, sessionKey);
            }
            return conservative(toolName, capability, context, sessionKey,
                    declared == null ? REASON_ACTION_MISSING : REASON_ACTION_UNKNOWN);
        }
        return new ResolvedOperation(narrowToWorkspace(descriptor, workspace, defaultWorkspace),
                action == null ? "" : action, REASON_ACTION_RESOLVED);
    }

    // ------------------------------------------------------------------
    // Built-in action table
    // ------------------------------------------------------------------

    private static boolean hasActionTable(String name) {
        return switch (name) {
            case "skills", "cron", "plugin", "task_board", "agent", "team",
                 "social_network", "harness", "spawn", "collaborate",
                 "rate_agent", "vote_leader", "message", "web_fetch", "web_search",
                 "subagent_control" -> true;
            default -> false;
        };
    }

    /** Returns {@code null} when the tool has no entry or does not implement the action. */
    private static OperationDescriptor describe(String name, String action, Map<String, Object> args,
                                                AgentExecutionContext context, String sessionKey,
                                                String workspace) {
        return switch (name) {
            case "skills" -> skills(action, args, context, sessionKey, workspace);
            case "cron" -> cron(action, args, context, sessionKey, workspace);
            case "plugin" -> plugin(action, args, context, sessionKey, workspace);
            case "task_board" -> taskBoard(action, args, context, sessionKey, workspace);
            case "agent" -> agent(action, args, context, sessionKey, workspace);
            case "team" -> team(action, args, context, sessionKey, workspace);
            case "social_network" -> socialNetwork(action, args, context, sessionKey, workspace);
            case "harness" -> harness(action, args, context, sessionKey, workspace);
            case "spawn" -> spawn(action, args, context, sessionKey, workspace);
            case "collaborate" -> collaborate(action, args, context, sessionKey, workspace);
            case "rate_agent", "vote_leader" -> rateOrVote(name, action, context, sessionKey, workspace);
            case "message" -> message(args, action, context, sessionKey, workspace);
            case "web_fetch" -> webFetch(args, action, context, sessionKey, workspace);
            case "web_search" -> webSearch(args, action, context, sessionKey, workspace);
            case "subagent_control" -> subagentControl(action, context, sessionKey, workspace);
            default -> null;
        };
    }

    private static OperationDescriptor subagentControl(String action,
                                                       AgentExecutionContext context, String sessionKey,
                                                       String workspace) {
        return switch (action) {
            case "list", "status" -> builder("subagent_control", action,
                    OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE).build();
            case "cancel" -> builder("subagent_control", action,
                    OperationDescriptor.OperationKind.TASK_CONTROL, context, sessionKey, workspace)
                    .risk(OperationDescriptor.Risk.NORMAL).build();
            default -> null;
        };
    }

    private static OperationDescriptor skills(String action, Map<String, Object> args,
                                              AgentExecutionContext context, String sessionKey,
                                              String workspace) {
        String skillName = text(args, "name");
        return switch (action) {
            case "list" -> builder("skills", action, OperationDescriptor.OperationKind.DIRECTORY_LIST, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "skills"))
                    .build();
            // invoke 只读取技能目录下的 SKILL.md，但 builtin 技能首次调用会被物化到缓存，
            // 因此这里按只读登记资源、由具体读取路径的 workspace 归属决定是否放行。
            case "invoke" -> builder("skills", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "skills", skillName, "SKILL.md"))
                    .build();
            case "search" -> builder("skills", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                    .networkTargets(list(text(args, "query")))
                    .build();
            case "install" -> builder("skills", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).write(true).externalSideEffect(true)
                    .risk(OperationDescriptor.Risk.HIGH)
                    .path(canonical(workspace, "skills"))
                    .networkTargets(list(installSource(args)))
                    .build();
            case "create", "edit" -> builder("skills", action, "create".equals(action) ? OperationDescriptor.OperationKind.FILE_WRITE
                            : OperationDescriptor.OperationKind.FILE_EDIT, context, sessionKey, workspace)
                    .read(true).write(true).risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "skills", skillName, "SKILL.md"))
                    .build();
            case "remove" -> builder("skills", action, OperationDescriptor.OperationKind.FILE_EDIT, context, sessionKey, workspace)
                    .read(true).write(true).delete(true).risk(OperationDescriptor.Risk.HIGH)
                    .path(canonical(workspace, "skills", skillName))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor cron(String action, Map<String, Object> args,
                                            AgentExecutionContext context, String sessionKey,
                                            String workspace) {
        return switch (action) {
            case "list" -> builder("cron", action, OperationDescriptor.OperationKind.DIRECTORY_LIST, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "cron"))
                    .build();
            case "add", "remove", "enable", "disable" -> builder("cron", action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                    .read(true).write(true).risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "cron", "jobs.json"))
                    .argv(list(text(args, "job_id")))
                    .build();
            // 权限调整由 CronTool 内部按"实际是否提权"决定是否弹专用确认卡；
            // 外层只登记控制面写操作，避免收紧权限也被通用文件写入门再拦一次。
            case "run", "permission" -> builder("cron", action, OperationDescriptor.OperationKind.TASK_CONTROL, context, sessionKey, workspace)
                    .write(true).risk(OperationDescriptor.Risk.NORMAL)
                    .effectScope("cron:" + text(args, "job_id"))
                    .argv(java.util.Arrays.asList(text(args, "job_id"), text(args, "job_name"), text(args, "mode")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor plugin(String action, Map<String, Object> args,
                                              AgentExecutionContext context, String sessionKey,
                                              String workspace) {
        return switch (action) {
            case "list" -> builder("plugin", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "plugins-state.json"))
                    .build();
            case "enable", "disable" -> builder("plugin", action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                    .read(true).write(true).risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "plugins-state.json"))
                    .argv(list(text(args, "plugin_id")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor taskBoard(String action, Map<String, Object> args,
                                                 AgentExecutionContext context, String sessionKey,
                                                 String workspace) {
        return switch (action) {
            case "list" -> builder("task_board", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "teams"))
                    .build();
            case "done", "cancel", "start" -> builder("task_board", action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                    .read(true).write(true).risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "teams"))
                    .argv(list(text(args, "task_id")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor agent(String action, Map<String, Object> args,
                                             AgentExecutionContext context, String sessionKey,
                                             String workspace) {
        return switch (action) {
            case "list", "status" -> builder("agent", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "agents"))
                    .build();
            case "create", "update", "delete" -> builder("agent", action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                    .read(true).write(true).delete("delete".equals(action))
                    .risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "agents", firstText(args, "agent_id", "name")))
                    .build();
            // message 会把内容投递给另一个智能体，属于对外发送而非本地状态写入。
            case "message" -> builder("agent", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                    .networkTargets(list(text(args, "agent_id")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor team(String action, Map<String, Object> args,
                                            AgentExecutionContext context, String sessionKey,
                                            String workspace) {
        return switch (action) {
            case "list" -> builder("team", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .path(canonical(workspace, "teams"))
                    .build();
            case "create", "update", "delete", "add_member", "remove_member" -> builder("team", action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                    .read(true).write(true).delete("delete".equals(action))
                    .risk(OperationDescriptor.Risk.NORMAL)
                    .path(canonical(workspace, "teams", text(args, "team_id")))
                    .build();
            case "broadcast", "task" -> builder("team", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                    .networkTargets(list(text(args, "team_id")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor socialNetwork(String action, Map<String, Object> args,
                                                     AgentExecutionContext context, String sessionKey,
                                                     String workspace) {
        return switch (action) {
            case "query", "status" -> builder("social_network", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .build();
            // send/broadcast 是真正离开本实例的发送动作，风险等级高于本地查询。
            case "send" -> builder("social_network", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.HIGH)
                    .networkTargets(list(text(args, "to")))
                    .build();
            case "broadcast" -> builder("social_network", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                    .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.HIGH)
                    .networkTargets(list(text(args, "channel")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor harness(String action, Map<String, Object> args,
                                               AgentExecutionContext context, String sessionKey,
                                               String workspace) {
        return switch (action) {
            // select 只做本地选型推荐，不启动任何任务。
            case "select" -> builder("harness", action, OperationDescriptor.OperationKind.FILE_READ, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.SAFE)
                    .build();
            // run 会进入 harness 循环并触达进程，按高危进程执行登记。
            case "run" -> builder("harness", action, OperationDescriptor.OperationKind.PROCESS_EXECUTION, context, sessionKey, workspace)
                    .read(true).risk(OperationDescriptor.Risk.HIGH)
                    .argv(list(text(args, "task")))
                    .build();
            default -> null;
        };
    }

    private static OperationDescriptor spawn(String action, Map<String, Object> args,
                                             AgentExecutionContext context, String sessionKey,
                                             String workspace) {
        if (!List.of("sync", "background", "auto").contains(action)) return null;
        // 各种审批模式都会派生真实子代理并消耗模型预算，权限继承与并发预算边界保持不变。
        return builder("spawn", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                .argv(list(text(args, "label")))
                .build();
    }

    private static OperationDescriptor collaborate(String action, Map<String, Object> args,
                                                   AgentExecutionContext context, String sessionKey,
                                                   String workspace) {
        if (!List.of("discuss", "tasks", "workflow").contains(action)) return null;
        return builder("collaborate", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                .build();
    }

    private static OperationDescriptor rateOrVote(String name, String action,
                                                  AgentExecutionContext context, String sessionKey,
                                                  String workspace) {
        // 这两个工具没有 action 参数：写入团队状态，不能按只读放行。
        if (!action.isBlank()) return null;
        return builder(name, action, OperationDescriptor.OperationKind.FILE_WRITE, context, sessionKey, workspace)
                .read(true).write(true).risk(OperationDescriptor.Risk.NORMAL)
                .path(canonical(workspace, "teams"))
                .build();
    }

    private static OperationDescriptor message(Map<String, Object> args, String action,
                                               AgentExecutionContext context, String sessionKey,
                                               String workspace) {
        return builder("message", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                .read(true).externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL)
                .networkTargets(list(firstText(args, "channel", "chat_id")))
                .build();
    }

    private static OperationDescriptor webFetch(Map<String, Object> args, String action,
                                                AgentExecutionContext context, String sessionKey,
                                                String workspace) {
        // 域名白名单与 SSRF 防护仍由 SafeHttpFetcher / RemoteUrlValidator 负责，这里只登记目标。
        return builder("web_fetch", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                .read(true).risk(OperationDescriptor.Risk.NORMAL)
                .networkTargets(list(text(args, "url")))
                .build();
    }

    private static OperationDescriptor webSearch(Map<String, Object> args, String action,
                                                 AgentExecutionContext context, String sessionKey,
                                                 String workspace) {
        return builder("web_search", action, OperationDescriptor.OperationKind.NETWORK_REQUEST, context, sessionKey, workspace)
                .read(true).risk(OperationDescriptor.Risk.NORMAL)
                .networkTargets(list(text(args, "query")))
                .build();
    }

    // ------------------------------------------------------------------
    // Fallbacks
    // ------------------------------------------------------------------

    /**
     * Coarse mapping used for tools outside the action table. It reproduces the
     * pre-existing behaviour for tools that have no per-action semantics.
     */
    private static ResolvedOperation registrationFallback(String toolName, ToolCapability capability,
                                                          AgentExecutionContext context, String sessionKey) {
        OperationDescriptor.OperationKind kind = coarseKind(capability);
        return new ResolvedOperation(OperationDescriptor.builder(toolName, kind)
                .read(capability.sideEffectType() == ToolCapability.SideEffectType.READ_ONLY)
                .externalSideEffect(capability.sideEffectType() == ToolCapability.SideEffectType.EXTERNAL)
                .risk(capability.sideEffectType() == ToolCapability.SideEffectType.EXTERNAL
                        ? OperationDescriptor.Risk.NORMAL : OperationDescriptor.Risk.SAFE)
                .effectScope("tool:" + toolName)
                .authority(context, sessionKey)
                .build(), "", REASON_REGISTRATION_FALLBACK);
    }

    /**
     * Unknown action, untrusted identity or unusable arguments. The operation
     * kind stays {@code UNKNOWN} so the policy layer must ask; nothing here can
     * be mistaken for a read-only pass.
     */
    private static ResolvedOperation conservative(String toolName, ToolCapability capability,
                                                  AgentExecutionContext context, String sessionKey,
                                                  String reasonCode) {
        return new ResolvedOperation(OperationDescriptor.builder(toolName,
                        OperationDescriptor.OperationKind.UNKNOWN)
                .read(capability.sideEffectType() == ToolCapability.SideEffectType.READ_ONLY)
                .write(capability.sideEffectType() == ToolCapability.SideEffectType.FILE_WRITE)
                .externalSideEffect(capability.sideEffectType() == ToolCapability.SideEffectType.EXTERNAL)
                .risk(OperationDescriptor.Risk.UNKNOWN)
                .effectScope("tool:" + toolName)
                .authority(context, sessionKey)
                .build(), "", reasonCode);
    }

    private static OperationDescriptor.OperationKind coarseKind(ToolCapability capability) {
        if (capability.networkBehavior() != ToolCapability.NetworkBehavior.NONE) {
            return OperationDescriptor.OperationKind.NETWORK_REQUEST;
        }
        return switch (capability.sideEffectType()) {
            case PROCESS -> OperationDescriptor.OperationKind.PROCESS_EXECUTION;
            case FILE_WRITE -> OperationDescriptor.OperationKind.FILE_WRITE;
            case READ_ONLY -> OperationDescriptor.OperationKind.FILE_READ;
            default -> OperationDescriptor.OperationKind.UNKNOWN;
        };
    }

    // ------------------------------------------------------------------
    // Argument helpers
    // ------------------------------------------------------------------

    /** Action parameter names used by the built-in tools, in resolution order. */
    private static String effectiveAction(Map<String, Object> args) {
        return firstText(args, "action", "operation", "mode");
    }

    /** Documented default when the action parameter is omitted. */
    private static String defaultAction(String name) {
        return switch (name) {
            case "plugin" -> "list";
            case "harness" -> "run";
            default -> null;
        };
    }

    /**
     * Marks the operation as outside the workspace when any canonical resource
     * escapes it.  Arguments are attacker-influenced, so a {@code ../} segment in
     * a skill or team name must not stay "within workspace" by default.
     */
    private static OperationDescriptor narrowToWorkspace(OperationDescriptor descriptor, String workspace,
                                                         String defaultWorkspace) {
        if (withinWorkspace(workspace, defaultWorkspace, descriptor.canonicalPaths())) return descriptor;
        return OperationDescriptor.builder(descriptor.toolId(), descriptor.operationKind())
                .action(descriptor.action())
                .paths(descriptor.canonicalPaths())
                .read(descriptor.read()).write(descriptor.write()).delete(descriptor.delete())
                .argv(descriptor.argv())
                .executableIdentity(descriptor.executableIdentity())
                .cwd(descriptor.cwd())
                .networkTargets(descriptor.networkTargets())
                .externalSideEffect(descriptor.externalSideEffect())
                .scriptHash(descriptor.scriptHash())
                .risk(descriptor.risk())
                .effectScope(descriptor.effectScope())
                .withinWorkspace(false)
                .sandboxAvailable(descriptor.sandboxAvailable())
                .hardDeny(descriptor.hardDeny())
                .hardDenyReason(descriptor.hardDenyReason())
                .actorId(descriptor.actorId()).tenantId(descriptor.tenantId())
                .projectId(descriptor.projectId())
                .rootExecutionId(descriptor.rootExecutionId())
                .sessionId(descriptor.sessionId())
                .build();
    }

    private static String installSource(Map<String, Object> args) {
        String repo = text(args, "repo");
        if (repo == null) return null;
        // 压缩包来源允许 "url|skill-name"，授权只应针对真实网络目标。
        int separator = repo.indexOf('|');
        return separator < 0 ? repo : repo.substring(0, separator);
    }

    private static String text(Map<String, Object> args, String key) {
        if (args == null || key == null) return null;
        Object value = args.get(key);
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String firstText(Map<String, Object> args, String... keys) {
        for (String key : keys) {
            String value = text(args, key);
            if (value != null) return value;
        }
        return null;
    }

    private static List<String> list(String value) {
        return value == null ? List.of() : List.of(value);
    }

    /**
     * @param action declared action, carried into the descriptor so that a grant
     *               obtained for one action is never reused for another
     */
    private static OperationDescriptor.Builder builder(String toolName, String action,
                                                       OperationDescriptor.OperationKind kind,
                                                       AgentExecutionContext context,
                                                       String sessionKey, String workspace) {
        return OperationDescriptor.builder(toolName, kind)
                .action(action)
                .withinWorkspace(true)
                .effectScope("tool:" + toolName)
                .authority(context, sessionKey);
    }

    /** Absolute normalized path inside the workspace, or blank when the workspace is unknown. */
    private static String canonical(String workspace, String... segments) {
        if (workspace == null || workspace.isBlank()) return "";
        List<String> parts = new ArrayList<>();
        parts.add(workspace);
        for (String segment : segments) {
            if (segment != null && !segment.isBlank()) parts.add(segment);
        }
        return Paths.get(parts.get(0), parts.subList(1, parts.size()).toArray(new String[0]))
                .normalize().toAbsolutePath().toString();
    }

    /**
     * True when every canonical path still resolves inside the workspace.
     *
     * <p>Checks both {@code workspace} (the session's current selection) and
     * {@code defaultWorkspace} (the process default); desktop users may switch
     * the session workspace away from the default one mid-conversation without
     * losing access to resources under it — see {@link WorkspaceScope#withinAnyRoot}.</p>
     */
    public static boolean withinWorkspace(String workspace, String defaultWorkspace, List<String> canonicalPaths) {
        if (canonicalPaths == null || canonicalPaths.isEmpty()) return true;
        if ((workspace == null || workspace.isBlank()) && (defaultWorkspace == null || defaultWorkspace.isBlank())) {
            return true;
        }
        for (String candidate : canonicalPaths) {
            if (candidate == null || candidate.isBlank()) continue;
            if (!WorkspaceScope.withinAnyRoot(defaultWorkspace, workspace, resolveForScopeCheck(candidate))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves a candidate path the same way {@link WorkspaceScope#withinAnyRoot} resolves its
     * roots (via {@link SecurityGuard#resolveRealPath}), so symlinked temp/workspace dirs (e.g.
     * macOS {@code /var} → {@code /private/var}) compare equal. Candidates here often name
     * resources that do not exist yet (e.g. a skill about to be created), so fall back to plain
     * normalization when real-path resolution fails.
     */
    private static Path resolveForScopeCheck(String candidate) {
        try {
            return SecurityGuard.resolveRealPath(Paths.get(candidate));
        } catch (java.io.IOException | RuntimeException e) {
            return Paths.get(candidate).toAbsolutePath().normalize();
        }
    }
}
