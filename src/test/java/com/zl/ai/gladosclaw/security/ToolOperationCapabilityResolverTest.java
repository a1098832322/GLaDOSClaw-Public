package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolCapability;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link ToolOperationCapabilityResolver} 按动作解析测试（SAFE-05）。
 *
 * <p>核心契约：注册级能力只说明工具"大致做什么"，同一个工具的不同动作必须解析成
 * 不同操作；解析不出来时返回 UNKNOWN（策略层强制人工确认），不得按只读放行。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ToolOperationCapabilityResolverTest</pre>
 */
@DisplayName("按动作解析工具操作测试")
class ToolOperationCapabilityResolverTest {

    @TempDir Path workspace;

    private final ToolOperationCapabilityResolver resolver = new ToolOperationCapabilityResolver();

    /** 注册一个只有名字与 owner 的占位工具，用于验证身份边界。 */
    private static class NamedTool implements Tool {
        private final String name;
        NamedTool(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public String description() { return "test tool"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
        @Override public String execute(Map<String, Object> args) { return "ok"; }
    }

    private ToolRegistry registryWith(String toolName, String owner) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new NamedTool(toolName), owner);
        return registry;
    }

    private AgentExecutionContext context() {
        return new AgentExecutionContext(mock(LLMProvider.class), "openai", "gpt-4o",
                10, 4096, 128_000, false, 0.7, 1, null, null, 0L, null, null,
                "exec-1", "", "root-1", "actor-1", "tenant-1", "project-1", "web:s1");
    }

    private ToolOperationCapabilityResolver.ResolvedOperation resolve(String tool, Map<String, Object> args) {
        return resolver.resolve(tool, args, registryWith(tool, ToolRegistry.CORE_OWNER),
                context(), "web:s1", workspace.toString());
    }

    // ------------------------------------------------------------------
    // skills：注册级只有一个 orchestration 能力，动作差别最大
    // ------------------------------------------------------------------

    @Test
    @DisplayName("skills list：目录列举，只读且落在 workspace/skills 内")
    void skillsListIsDirectoryList() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved =
                resolve("skills", Map.of("action", "list"));

        assertEquals(ToolOperationCapabilityResolver.REASON_ACTION_RESOLVED, resolved.reasonCode());
        assertEquals("list", resolved.matchedAction());
        assertEquals(OperationDescriptor.OperationKind.DIRECTORY_LIST,
                resolved.descriptor().operationKind());
        assertTrue(resolved.descriptor().read());
        assertFalse(resolved.descriptor().write());
        assertTrue(resolved.descriptor().networkTargets().isEmpty());
        assertFalse(resolved.descriptor().externalSideEffect());
        assertTrue(resolved.descriptor().canonicalPaths().get(0)
                .startsWith(workspace.toString()));
        assertEquals(OperationDescriptor.Risk.SAFE, resolved.descriptor().risk());
    }

    @Test
    @DisplayName("skills install：网络 + 写入，且 networkTargets 记录真实来源")
    void skillsInstallIsNetworkPlusWrite() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolve("skills",
                Map.of("action", "install", "repo", "https://example.com/skill.zip|my-skill"));

        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST,
                resolved.descriptor().operationKind());
        assertTrue(resolved.descriptor().write());
        assertTrue(resolved.descriptor().externalSideEffect());
        assertEquals(List.of("https://example.com/skill.zip"), resolved.descriptor().networkTargets());
        assertEquals(OperationDescriptor.Risk.HIGH, resolved.descriptor().risk());
        assertTrue(resolved.descriptor().requiredActions().containsAll(List.of("read", "write", "network")));
    }

    @Test
    @DisplayName("skills 各动作两两产生不同指纹：SESSION 授权不会跨动作复用")
    void skillsActionsProduceDistinctFingerprints() {
        String list = resolve("skills", Map.of("action", "list")).descriptor().fingerprint();
        String invoke = resolve("skills", Map.of("action", "invoke", "name", "demo"))
                .descriptor().fingerprint();
        String install = resolve("skills", Map.of("action", "install", "repo", "owner/repo"))
                .descriptor().fingerprint();
        String remove = resolve("skills", Map.of("action", "remove", "name", "demo"))
                .descriptor().fingerprint();

        assertEquals(4, java.util.Set.of(list, invoke, install, remove).size());
    }

    @Test
    @DisplayName("同工具不同动作：list 与 install 的 requiredActions 不同")
    void listAndInstallRequireDifferentCapabilities() {
        List<String> list = resolve("skills", Map.of("action", "list")).descriptor().requiredActions();
        List<String> install = resolve("skills", Map.of("action", "install", "repo", "owner/repo"))
                .descriptor().requiredActions();

        assertFalse(list.contains("network"));
        assertTrue(install.contains("network"));
        assertTrue(install.contains("write"));
    }

    @Test
    @DisplayName("cron permission：控制面写操作，提权确认由工具按实际档位变化决定")
    void cronPermissionIsTaskControl() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolve("cron",
                Map.of("action", "permission", "job_id", "job-1", "mode", "FULL_AUTO"));

        assertEquals(ToolOperationCapabilityResolver.REASON_ACTION_RESOLVED, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.TASK_CONTROL, resolved.descriptor().operationKind());
        assertTrue(resolved.descriptor().write());
        assertEquals("permission", resolved.descriptor().action());
        assertFalse(resolved.descriptor().forceConfirmation(),
                "外层不能一律强制确认，否则收紧权限也会被拦截");
    }

    // ------------------------------------------------------------------
    // 保守后备
    // ------------------------------------------------------------------

    @Test
    @DisplayName("未知动作：解析为 UNKNOWN，不按只读放行")
    void unknownActionIsConservative() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved =
                resolve("skills", Map.of("action", "bogus"));

        assertEquals(ToolOperationCapabilityResolver.REASON_ACTION_UNKNOWN, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.UNKNOWN, resolved.descriptor().operationKind());
        assertEquals(OperationDescriptor.Risk.UNKNOWN, resolved.descriptor().risk());
    }

    @Test
    @DisplayName("缺少 action 参数：解析为 UNKNOWN（skills 的 action 是必填项）")
    void missingActionIsConservative() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolve("skills", Map.of());

        assertEquals(ToolOperationCapabilityResolver.REASON_ACTION_MISSING, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.UNKNOWN, resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("插件 owner 注册的同名 skills 工具：不套用内置动作表，list 也要人工确认")
    void pluginOwnedToolDoesNotInheritBuiltInTable() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolver.resolve("skills",
                Map.of("action", "list"), registryWith("skills", "third-party-plugin"),
                context(), "web:s1", workspace.toString());

        assertEquals(ToolOperationCapabilityResolver.REASON_UNTRUSTED_OWNER, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.UNKNOWN, resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("mcp_ 前缀工具：即使 owner 为 core 也不套用内置动作表")
    void mcpPrefixedToolIsNotTrusted() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolver.resolve("mcp_skills",
                Map.of("action", "list"), registryWith("mcp_skills", ToolRegistry.CORE_OWNER),
                context(), "web:s1", workspace.toString());

        assertEquals(ToolOperationCapabilityResolver.REASON_UNTRUSTED_OWNER, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.UNKNOWN, resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("路径逃逸的技能名：withinWorkspace 置为 false")
    void escapingResourceIsMarkedOutsideWorkspace() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved =
                resolve("skills", Map.of("action", "remove", "name", "../../etc"));

        assertFalse(resolved.descriptor().withinWorkspace());
    }

    @Test
    @DisplayName("workspace 未知时不伪造路径：canonicalPaths 为空且仍视为 workspace 内")
    void unknownWorkspaceYieldsNoCanonicalPath() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolver.resolve("skills",
                Map.of("action", "create", "name", "demo"), registryWith("skills", ToolRegistry.CORE_OWNER),
                context(), "web:s1", "");

        assertTrue(resolved.descriptor().canonicalPaths().isEmpty());
        assertTrue(resolved.descriptor().withinWorkspace());
    }

    @Test
    @DisplayName("切到会话工作空间后，解析落在默认工作空间下的资源仍视为 workspace 内")
    void pathUnderDefaultWorkspaceStaysWithinScopeAfterSwitchingSessionWorkspace(@TempDir Path defaultWorkspace)
            throws Exception {
        // desktop 用户把会话工作空间切到另一个目录（这里的 workspace 字段）后，skills 名字里
        // 的 "../" 把规范化路径（workspace/skills/<name>）带回了默认工作空间下的 skills 目录。
        // 这不该被判定为"工作空间外"：默认工作空间本身仍是一个合法根。
        Path sessionSkillsDir = workspace.resolve("skills");
        String relativeEscape = sessionSkillsDir.relativize(defaultWorkspace).toString();
        String name = relativeEscape + "/demo-skill";

        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolver.resolve("skills",
                Map.of("action", "remove", "name", name), registryWith("skills", ToolRegistry.CORE_OWNER),
                context(), "web:s1", workspace.toString(), defaultWorkspace.toString());

        assertTrue(resolved.descriptor().withinWorkspace());
    }

    // ------------------------------------------------------------------
    // 其它工具的动作表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("cron add 是写入、cron list 是只读")
    void cronAddVersusList() {
        assertEquals(OperationDescriptor.OperationKind.FILE_WRITE,
                resolve("cron", Map.of("action", "add", "message", "hi")).descriptor().operationKind());
        assertEquals(OperationDescriptor.OperationKind.DIRECTORY_LIST,
                resolve("cron", Map.of("action", "list")).descriptor().operationKind());
    }

    @Test
    @DisplayName("agent message 是对外发送，agent status 是本地读取")
    void agentMessageVersusStatus() {
        assertTrue(resolve("agent", Map.of("operation", "message", "agent_id", "a1"))
                .descriptor().externalSideEffect());
        assertFalse(resolve("agent", Map.of("operation", "status", "agent_id", "a1"))
                .descriptor().externalSideEffect());
    }

    @Test
    @DisplayName("operation 参数名同样被识别（agent / team 用 operation）")
    void operationParameterIsRecognized() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved =
                resolve("team", Map.of("operation", "create", "team_id", "t1"));

        assertEquals("create", resolved.matchedAction());
        assertEquals(OperationDescriptor.OperationKind.FILE_WRITE, resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("mode 参数名同样被识别（spawn / collaborate 用 mode）")
    void modeParameterIsRecognized() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved =
                resolve("collaborate", Map.of("mode", "discuss", "topic", "t"));

        assertEquals("discuss", resolved.matchedAction());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST,
                resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("harness select 只读、harness run 按高危进程执行")
    void harnessSelectVersusRun() {
        assertEquals(OperationDescriptor.OperationKind.FILE_READ,
                resolve("harness", Map.of("action", "select", "task", "t")).descriptor().operationKind());
        OperationDescriptor run = resolve("harness", Map.of("action", "run", "task", "t")).descriptor();
        assertEquals(OperationDescriptor.OperationKind.PROCESS_EXECUTION, run.operationKind());
        assertEquals(OperationDescriptor.Risk.HIGH, run.risk());
    }

    @Test
    @DisplayName("subagent_control cancel is a non-approval task control action")
    void subagentControlCancelUsesTaskControlKind() {
        OperationDescriptor descriptor = resolve("subagent_control", Map.of("action", "cancel"))
                .descriptor();

        assertEquals(OperationDescriptor.OperationKind.TASK_CONTROL, descriptor.operationKind());
        assertTrue(descriptor.requiredActions().contains("control"));
        assertFalse(descriptor.externalSideEffect());
    }

    @Test
    @DisplayName("缺省动作：plugin 默认 list、harness 默认 run")
    void documentedDefaultsAreApplied() {
        assertEquals("list", resolve("plugin", Map.of()).matchedAction());
        assertEquals("run", resolve("harness", Map.of("task", "t")).matchedAction());
    }

    @Test
    @DisplayName("无 action 参数的工具：rate_agent 按团队状态写入，不按只读")
    void rateAgentIsNotTreatedAsReadOnly() {
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolve("rate_agent",
                Map.of("target_agent_id", "a1", "score", 5));

        assertEquals(OperationDescriptor.OperationKind.FILE_WRITE, resolved.descriptor().operationKind());
        assertTrue(resolved.descriptor().write());
    }

    @Test
    @DisplayName("web_fetch / web_search：登记真实网络目标，但不算对外发送")
    void networkToolsRegisterTargets() {
        OperationDescriptor fetch = resolve("web_fetch", Map.of("url", "https://example.com/a"))
                .descriptor();
        assertEquals(List.of("https://example.com/a"), fetch.networkTargets());
        assertFalse(fetch.externalSideEffect());

        assertEquals(List.of("gpt-5 pricing"),
                resolve("web_search", Map.of("query", "gpt-5 pricing")).descriptor().networkTargets());
    }

    @Test
    @DisplayName("动作表之外的工具：退回注册能力，行为与旧实现一致")
    void toolsOutsideTheTableKeepRegistrationSemantics() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new NamedTool("some_new_tool"), ToolRegistry.CORE_OWNER,
                ToolCapability.forBuiltIn("web_fetch"));
        ToolOperationCapabilityResolver.ResolvedOperation resolved = resolver.resolve("some_new_tool",
                Map.of(), registry, context(), "web:s1", workspace.toString());

        assertEquals(ToolOperationCapabilityResolver.REASON_REGISTRATION_FALLBACK, resolved.reasonCode());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST,
                resolved.descriptor().operationKind());
    }

    @Test
    @DisplayName("身份信息来自执行上下文，不读工具参数")
    void authorityComesFromExecutionContext() {
        OperationDescriptor descriptor = resolve("skills", Map.of(
                "action", "list", "actorId", "spoofed", "sessionId", "spoofed"))
                .descriptor();

        assertEquals("actor-1", descriptor.actorId());
        assertEquals("tenant-1", descriptor.tenantId());
        assertEquals("root-1", descriptor.rootExecutionId());
        assertEquals("web:s1", descriptor.sessionId());
    }

    @Test
    @DisplayName("同一动作重复解析结果稳定（指纹可复现）")
    void resolutionIsDeterministic() {
        String first = resolve("skills", Map.of("action", "list")).descriptor().fingerprint();
        String second = resolve("skills", Map.of("action", "list")).descriptor().fingerprint();

        assertEquals(first, second);
    }

    @Test
    @DisplayName("动作参与指纹：仅动作不同的两个 descriptor 指纹不同")
    void actionParticipatesInFingerprint() {
        OperationDescriptor list = resolve("skills", Map.of("action", "list")).descriptor();
        OperationDescriptor base = OperationDescriptor.builder("skills", list.operationKind())
                .paths(list.canonicalPaths()).read(true)
                .authority(context(), "web:s1").build();

        assertNotEquals(base.fingerprint(), list.fingerprint());
    }
}
