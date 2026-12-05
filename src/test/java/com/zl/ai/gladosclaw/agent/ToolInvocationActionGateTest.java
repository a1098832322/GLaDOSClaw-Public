package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.security.ApprovalAuditLedger;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.tools.InternalApprovalAware;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 通用能力门按动作解析的端到端测试（SAFE-05）。
 *
 * <p>走真实入口 {@link ToolInvocationService#execute}，而不是直接调用解析器：
 * 修复前的缺口正是"通用门从不读 action"，只有从入口断言才能证明缺口已闭合。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ToolInvocationActionGateTest</pre>
 */
@DisplayName("工具调用通用门按动作解析测试")
class ToolInvocationActionGateTest {

    @TempDir Path workspace;

    /** 只记录参数、不做任何副作用的占位工具。 */
    private static class RecordingTool implements Tool {
        private final String name;
        final AtomicReference<Map<String, Object>> lastArgs = new AtomicReference<>();
        RecordingTool(String name) { this.name = name; }
        @Override public String name() { return name; }
        @Override public String description() { return "recording tool"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
        @Override public String execute(Map<String, Object> args) {
            lastArgs.set(args);
            return "ok";
        }
    }

    private AgentExecutionContext context() {
        return new AgentExecutionContext(mock(LLMProvider.class), "openai", "gpt-4o",
                10, 4096, 128_000, false, 0.7, 1, null, null, 0L, null, null,
                "exec-1", "", "root-1", "actor-1", "tenant-1", "project-1", "web:s1");
    }

    private ToolInvocationService serviceWith(Tool tool, String owner, SecurityApprovalService approvals) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool, owner);
        ToolInvocationService service = new ToolInvocationService(registry);
        service.setSecurityApprovalService(approvals);
        service.setExecutionWorkspace(workspace.toString());
        return service;
    }

    private String invoke(ToolInvocationService service, String toolName, Map<String, Object> args) {
        return service.execute(new ToolCall("call-" + toolName, toolName, args),
                "web:s1", null, context(), null, null);
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("skills list：只读动作不生成审批卡，工具正常执行")
    void skillsListNeedsNoApproval() {
        SecurityApprovalService approvals = new SecurityApprovalService();
        RecordingTool skills = new RecordingTool("skills");
        ToolInvocationService service = serviceWith(skills, ToolRegistry.CORE_OWNER, approvals);

        String result = invoke(service, "skills", Map.of("action", "list"));

        assertEquals("ok", result);
        assertTrue(approvals.getPending().isEmpty(), "list 是只读动作，不应生成审批卡");
        assertEquals(Map.of("action", "list"), skills.lastArgs.get());
    }

    @Test
    @DisplayName("skills install：生成审批卡，且要求网络与写入能力")
    void skillsInstallRequiresNetworkAndWriteApproval() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        // 验证审批门的动作解析逻辑，固定 MANUAL 档以确保 install 触发审批卡
        // （AUTO 档范围内自治会放行网络+写工作区，见 E1）。
        approvals.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.MANUAL);
        approvals.setTimeoutMillis(2_000);
        ToolInvocationService service = serviceWith(new RecordingTool("skills"),
                ToolRegistry.CORE_OWNER, approvals);

        String[] result = new String[1];
        Thread worker = new Thread(() -> result[0] = invoke(service, "skills",
                Map.of("action", "install", "repo", "owner/repo")));
        worker.start();

        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertNotNull(pending.operation, "审批卡必须带结构化操作");
        assertEquals("install", pending.operation.action());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST, pending.operation.operationKind());
        assertTrue(pending.operation.requiredActions().containsAll(java.util.List.of("write", "network")),
                "install 必须同时要求写入与网络能力：" + pending.operation.requiredActions());
        assertTrue(pending.operation.canonicalPaths().stream()
                        .anyMatch(path -> path.endsWith(java.io.File.separator + "skills")),
                "install 的落盘目标必须登记为 workspace/skills：" + pending.operation.canonicalPaths());

        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertFalse(worker.isAlive());
        assertEquals("ok", result[0]);
    }

    @Test
    @DisplayName("未知动作：生成审批卡而不是按只读放行")
    void unknownActionIsNeverAutoAllowed() {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        ToolInvocationService service = serviceWith(new RecordingTool("skills"),
                ToolRegistry.CORE_OWNER, approvals);

        String result = invoke(service, "skills", Map.of("action", "bogus"));

        // invoke 会阻塞到审批超时，所以"是否进入人工确认"要看审计账本，而不是待办列表。
        assertTrue(result.startsWith("Error:"), "未获批准时不应执行：" + result);
        assertEquals(1, requestedCount(approvals), "未知动作必须进入人工确认");
        assertEquals("UNKNOWN_OPERATION", lastRequestedRule(approvals));
    }

    @Test
    @DisplayName("插件注册的同名 skills 工具：即使传 list 也必须人工确认")
    void pluginOwnedToolCannotInheritReadOnlyTreatment() {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        ToolInvocationService service = serviceWith(new RecordingTool("skills"),
                "third-party-plugin", approvals);

        String result = invoke(service, "skills", Map.of("action", "list"));

        assertTrue(result.startsWith("Error:"), result);
        assertEquals(1, requestedCount(approvals), "插件工具不继承内置工具的只读待遇");
        assertEquals("UNKNOWN_OPERATION", lastRequestedRule(approvals));
    }

    @Test
    @DisplayName("SESSION 授权不跨动作复用：对 list 授权后 remove 仍需重新审批")
    void sessionGrantIsNotReusedAcrossActions() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        // 固定 MANUAL 档以触发 remove 的审批卡（AUTO 范围内自治会放行）。
        approvals.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.MANUAL);
        approvals.setTimeoutMillis(2_000);
        ToolInvocationService service = serviceWith(new RecordingTool("skills"),
                ToolRegistry.CORE_OWNER, approvals);

        // 先对 list 拿到 SESSION 授权。
        String[] first = new String[1];
        Thread listWorker = new Thread(() -> first[0] = invoke(service, "skills", Map.of("action", "list")));
        listWorker.start();
        listWorker.join(2_000);
        assertEquals("ok", first[0], "list 只读，无需授权");

        OperationDescriptor listOperation = OperationDescriptor.builder("skills",
                        OperationDescriptor.OperationKind.DIRECTORY_LIST)
                .action("list").paths(java.util.List.of(workspace.resolve("skills").toString()))
                .read(true).risk(OperationDescriptor.Risk.SAFE)
                .authority(context(), "web:s1").build();
        String[] granted = new String[1];
        Thread grantWorker = new Thread(() -> granted[0] = String.valueOf(approvals.requestOperation(
                "web:s1", context(), listOperation, "list", "skills", "tool:skills")));
        grantWorker.start();
        SecurityApprovalService.PendingApproval listCard = awaitPending(approvals);
        assertTrue(approvals.resolve(listCard.id, true, SecurityApprovalService.ApprovalScope.SESSION));
        grantWorker.join(2_000);
        assertFalse(grantWorker.isAlive());

        // 同一个工具换动作：remove 不能被 list 的 SESSION 授权覆盖。
        String[] second = new String[1];
        Thread removeWorker = new Thread(() -> second[0] = invoke(service, "skills",
                Map.of("action", "remove", "name", "demo")));
        removeWorker.start();
        SecurityApprovalService.PendingApproval removeCard = awaitPending(approvals);

        assertEquals("remove", removeCard.operation.action());
        assertFalse(removeCard.operation.fingerprint().equals(listOperation.fingerprint()),
                "不同动作必须产生不同指纹，否则 SESSION 授权会被跨动作复用");
        assertEquals(OperationDescriptor.OperationKind.FILE_EDIT, removeCard.operation.operationKind());
        assertTrue(removeCard.operation.delete());

        assertTrue(approvals.resolve(removeCard.id, true));
        removeWorker.join(2_000);
        assertFalse(removeWorker.isAlive());
        assertEquals("ok", second[0]);
    }

    @Test
    @DisplayName("动作表之外的工具保持原有语义：web_fetch 仍按网络请求进入审批")
    void toolOutsideTableKeepsNetworkSemantics() {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        // 手动模式下网络访问进入审批（§4.3）；智能/自动模式按操作分类处理。
        approvals.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.MANUAL);
        ToolInvocationService service = serviceWith(new RecordingTool("web_fetch"),
                ToolRegistry.CORE_OWNER, approvals);

        String result = invoke(service, "web_fetch", Map.of("url", "https://example.com/a"));

        assertTrue(result.startsWith("Error:"), result);
        assertEquals(1, requestedCount(approvals));
        ApprovalAuditLedger.ApprovalAuditEvent requested = lastRequestedEvent(approvals);
        assertEquals("web_fetch", requested.toolId());
        assertTrue(requested.capabilities().contains("network"),
                "网络工具必须要求网络能力：" + requested.capabilities());
    }

    /** 记录内部审批上下文是否绑定的占位工具。 */
    private static class InternalApprovalRecordingTool implements Tool, InternalApprovalAware {
        private final String name;
        volatile SecurityApprovalService service;
        volatile String sessionKey;
        volatile AgentExecutionContext context;
        volatile boolean cleared;

        InternalApprovalRecordingTool(String name) { this.name = name; }

        @Override public String name() { return name; }
        @Override public String description() { return "recording tool"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
        @Override public String execute(Map<String, Object> args) { return "ok"; }

        @Override
        public void setInternalApprovalContext(SecurityApprovalService service, String sessionKey,
                                               AgentExecutionContext context) {
            this.service = service;
            this.sessionKey = sessionKey;
            this.context = context;
        }

        @Override public void clearInternalApprovalContext() { cleared = true; }
    }

    @Test
    @DisplayName("内部审批上下文只借用通道：不豁免工具级能力闸门，且调用后清理")
    void internalApprovalContextDoesNotBypassCapabilityGate() throws Exception {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(2_000);
        approvals.setApprovalMode(com.zl.ai.gladosclaw.config.AgentSecurityConfig.ApprovalMode.MANUAL);
        InternalApprovalRecordingTool tool = new InternalApprovalRecordingTool("web_fetch");
        ToolInvocationService service = serviceWith(tool, ToolRegistry.CORE_OWNER, approvals);

        String[] result = new String[1];
        Thread worker = new Thread(() -> result[0] = invoke(service, "web_fetch",
                Map.of("url", "https://example.com/a")));
        worker.start();

        // 手动模式下能力闸门照常先开一张网络授权卡：实现本接口不等于自己做了授权。
        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST,
                pending.operation.operationKind());
        assertTrue(approvals.resolve(pending.id, true));
        worker.join(2_000);
        assertFalse(worker.isAlive());

        assertEquals("ok", result[0]);
        assertNotNull(tool.service, "工具必须拿到审批通道");
        assertEquals("web:s1", tool.sessionKey);
        assertNotNull(tool.context, "工具必须拿到执行上下文");
        assertTrue(tool.cleared, "调用结束后必须清理线程绑定，避免残留到下一次调用");
    }

    private static SecurityApprovalService.PendingApproval firstPending(SecurityApprovalService approvals) {
        return approvals.getPending().stream().findFirst().orElseThrow();
    }

    /** 审批卡不暴露 reasonCode，策略判定理由记录在审计账本的 matchedRule 上。 */
    private static String lastRequestedRule(SecurityApprovalService approvals) {
        return approvals.getAuditLedger().events().stream()
                .filter(event -> "requested".equals(event.eventType()))
                .reduce((first, second) -> second)
                .map(ApprovalAuditLedger.ApprovalAuditEvent::matchedRule)
                .orElseThrow();
    }

    private static long requestedCount(SecurityApprovalService approvals) {
        return approvals.getAuditLedger().metrics().get("manualPromptCount");
    }

    private static ApprovalAuditLedger.ApprovalAuditEvent lastRequestedEvent(
            SecurityApprovalService approvals) {
        return approvals.getAuditLedger().events().stream()
                .filter(event -> "requested".equals(event.eventType()))
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    private static SecurityApprovalService.PendingApproval awaitPending(SecurityApprovalService approvals)
            throws Exception {
        for (int i = 0; i < 600; i++) {
            SecurityApprovalService.PendingApproval pending = approvals.getPending().stream()
                    .findFirst().orElse(null);
            if (pending != null) return pending;
            Thread.sleep(5);
        }
        throw new AssertionError("通用门没有创建审批卡");
    }
}
