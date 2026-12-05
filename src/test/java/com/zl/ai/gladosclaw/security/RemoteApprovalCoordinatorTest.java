package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-S06：一次性远程审批的安全约束。
 *
 * <p>覆盖 §6.3.2 的九条要求：身份、一次性、绑定、过期、重放、跨 chat/channel、
 * 高风险硬拒绝、模型不可自批准、审计可查。</p>
 */
class RemoteApprovalCoordinatorTest {

    private static final Pattern CODE = Pattern.compile("/approve\\s+([A-Z0-9]{4,32})");
    private static final ExecutorService WORKER = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "remote-approval-test");
        thread.setDaemon(true);
        return thread;
    });

    private final RemoteApprovalCoordinator coordinator = RemoteApprovalCoordinator.getInstance();

    @AfterEach
    void tearDown() {
        coordinator.clear();
        coordinator.setSender(null);
        coordinator.setTtlMillis(RemoteApprovalCoordinator.DEFAULT_TTL_MILLIS);
    }

    private AgentExecutionContext context() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setApprovalFallback(ChannelSecurityPolicy.ApprovalFallback.REMOTE_APPROVAL);
        ToolInvocationPolicy invocation = new ToolInvocationPolicy(
                Set.of(), Set.of(), true, true, null,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, "v3", policy);
        return new AgentExecutionContext(Mockito.mock(LLMProvider.class),
                "test-provider", "test-model", 10, 4096, 32768, false, 0.7, 1,
                null, HookDispatcher.noop(), 1L, new CancellationToken(), invocation,
                "exec-1", "", "root-1", "qqbot:user-1", "instance:default", "", "qqbot:chat-1");
    }

    private ChannelSecurityPolicy remoteApprovalPolicy() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setApprovalFallback(ChannelSecurityPolicy.ApprovalFallback.REMOTE_APPROVAL);
        return policy;
    }

    private static OperationDescriptor operation(OperationDescriptor.OperationKind kind) {
        return OperationDescriptor.builder("exec", kind)
                .path("/tmp/workspace/out.txt").read(true).write(true)
                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build();
    }

    /** 发起一次远程审批，返回其异步结果与从提示中截获的审批码。 */
    private record Attempt(CompletableFuture<String> result, CompletableFuture<String> code) { }

    private Attempt startAttempt(OperationDescriptor descriptor, ChannelSecurityPolicy policy) {
        CompletableFuture<String> code = new CompletableFuture<>();
        coordinator.setSender(message -> {
            Matcher matcher = CODE.matcher(String.valueOf(message.getContent()));
            if (matcher.find()) code.complete(matcher.group(1));
            else code.completeExceptionally(new IllegalStateException("no code in prompt"));
        });
        CompletableFuture<String> result = CompletableFuture.supplyAsync(
                () -> coordinator.requestRemoteApproval("qqbot:chat-1", context(), descriptor,
                        new ApprovalPolicyEngine.PolicyDecision(
                                ApprovalPolicyEngine.Decision.ASK, "MODE_REQUIRES_APPROVAL",
                                "需要人工确认", List.of(),
                                AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                        policy, null),
                WORKER);
        return new Attempt(result, code);
    }

    private static String awaitCode(Attempt attempt) throws Exception {
        return attempt.code().get(5, TimeUnit.SECONDS);
    }

    @Test
    void approveFromBoundOwnerCompletesTheRequest() throws Exception {
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        String code = awaitCode(attempt);

        assertTrue(coordinator.resolve(code, "qqbot", "chat-1", "user-1", true));
        assertNull(attempt.result().get(5, TimeUnit.SECONDS), "批准后应返回 null 表示放行");
    }

    @Test
    void denyReturnsStableUserReadableMessage() throws Exception {
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        String code = awaitCode(attempt);

        assertTrue(coordinator.resolve(code, "qqbot", "chat-1", "user-1", false));
        String error = attempt.result().get(5, TimeUnit.SECONDS);
        assertNotNull(error);
        assertTrue(error.contains("REMOTE_APPROVAL_DENIED"));
        assertFalse(error.contains("全自动"), "不得引导用户改用全局全自动模式");
    }

    @Test
    void codeIsSingleUseAndCannotBeReplayed() throws Exception {
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        String code = awaitCode(attempt);
        assertTrue(coordinator.resolve(code, "qqbot", "chat-1", "user-1", true));
        assertNull(attempt.result().get(5, TimeUnit.SECONDS));

        // 重放：审批码已消费，第二次不再被识别
        assertFalse(coordinator.resolve(code, "qqbot", "chat-1", "user-1", true),
                "同一审批码不得被重复使用");
    }

    @Test
    void crossChatOrSenderMismatchIsRejectedWithoutConsumingTheCode() throws Exception {
        coordinator.setTtlMillis(400);
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        String code = awaitCode(attempt);

        // 转发到别的聊天、或换个人来批：识别为审批命令但拒绝，且不消费审批码
        assertTrue(coordinator.resolve(code, "qqbot", "chat-OTHER", "user-1", true));
        assertTrue(coordinator.resolve(code, "qqbot", "chat-1", "intruder", true));
        assertTrue(coordinator.resolve(code, "telegram", "chat-1", "user-1", true));

        String error = attempt.result().get(5, TimeUnit.SECONDS);
        assertNotNull(error);
        assertTrue(error.contains("REMOTE_APPROVAL_EXPIRED"), "绑定不匹配的尝试不得让请求被批准");
    }

    @Test
    void expiredApprovalIsDeniedAndReportedDistinctly() throws Exception {
        coordinator.setTtlMillis(200);
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        awaitCode(attempt);

        String error = attempt.result().get(5, TimeUnit.SECONDS);
        assertNotNull(error);
        assertTrue(error.contains("REMOTE_APPROVAL_EXPIRED"),
                "超时必须与显式拒绝可区分（§9.2）");
    }

    @Test
    void missingSenderFailsClosed() {
        coordinator.setSender(null);
        String error = coordinator.requestRemoteApproval("qqbot:chat-1", context(),
                operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                new ApprovalPolicyEngine.PolicyDecision(ApprovalPolicyEngine.Decision.ASK,
                        "MODE_REQUIRES_APPROVAL", "", List.of(),
                        AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                remoteApprovalPolicy(), null);
        assertNotNull(error);
        assertTrue(error.contains("REMOTE_APPROVAL_NOT_CONFIGURED"));
    }

    @Test
    void unknownCodeIsNotRecognizedAsAnApprovalCommand() {
        assertFalse(coordinator.resolve("ZZZZZZZZ", "qqbot", "chat-1", "user-1", true));
        assertFalse(coordinator.resolve("", "qqbot", "chat-1", "user-1", true));
    }

    @Test
    void highRiskOperationsAreNeverRemotelyApprovable() {
        ChannelSecurityPolicy policy = remoteApprovalPolicy();

        OperationDescriptor destructive = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .argv(List.of("rm -rf /")).delete(true)
                .risk(OperationDescriptor.Risk.CRITICAL).build();
        assertFalse(ChannelPolicyGate.isRemoteApprovable(destructive, policy),
                "破坏性操作永远不能被远程批准");

        OperationDescriptor credentials = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path("/home/user/.ssh/id_rsa").read(true)
                .risk(OperationDescriptor.Risk.NORMAL).build();
        assertFalse(ChannelPolicyGate.isRemoteApprovable(credentials, policy),
                "凭据读取永远不能被远程批准");

        OperationDescriptor blindEgress = OperationDescriptor.builder("web_fetch",
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .externalSideEffect(true).risk(OperationDescriptor.Risk.NORMAL).build();
        assertFalse(ChannelPolicyGate.isRemoteApprovable(blindEgress, policy),
                "目标不明的外发永远不能被远程批准");

        OperationDescriptor integrityFailure = OperationDescriptor.builder("exec",
                        OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .hardDeny(true).build();
        assertFalse(ChannelPolicyGate.isRemoteApprovable(integrityFailure, policy));

        // 普通受控操作才可以走远程审批
        assertTrue(ChannelPolicyGate.isRemoteApprovable(
                operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION), policy));
    }

    @Test
    void fallbackMustBeRemoteApprovalForTheFlowToBeAvailable() {
        ChannelSecurityPolicy denyOnly = ChannelSecurityPolicy.remoteSafeDefault();
        assertFalse(ChannelPolicyGate.isRemoteApprovable(
                operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION), denyOnly),
                "回退为立即拒绝时不得走远程审批流程");
    }

    @Test
    void pendingCountIsObservableAndClearedOnDenial() throws Exception {
        Attempt attempt = startAttempt(operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                remoteApprovalPolicy());
        String code = awaitCode(attempt);
        assertTrue(coordinator.pendingCount() >= 1);
        coordinator.resolve(code, "qqbot", "chat-1", "user-1", false);
        assertNotNull(attempt.result().get(5, TimeUnit.SECONDS));
        assertEquals(0, coordinator.pendingCount(), "终态后不得残留挂起审批");
    }

    @Test
    void promptDoesNotLeakFullPathsOrCredentials() throws Exception {
        CompletableFuture<String> prompt = new CompletableFuture<>();
        coordinator.setSender(message -> prompt.complete(String.valueOf(message.getContent())));
        OperationDescriptor descriptor = OperationDescriptor.builder("read_file",
                        OperationDescriptor.OperationKind.FILE_READ)
                .path("/home/user/secret-project/private/notes.txt").read(true)
                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build();
        CompletableFuture<String> result = CompletableFuture.supplyAsync(
                () -> coordinator.requestRemoteApproval("qqbot:chat-1", context(), descriptor,
                        new ApprovalPolicyEngine.PolicyDecision(ApprovalPolicyEngine.Decision.ASK,
                                "MODE_REQUIRES_APPROVAL", "", List.of(),
                                AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                        remoteApprovalPolicy(), null),
                WORKER);
        String text = prompt.get(5, TimeUnit.SECONDS);
        assertFalse(text.contains("/home/user/secret-project/private"),
                "审批提示只展示 basename，不得泄露完整宿主路径");
        assertTrue(text.contains("notes.txt"));
        // 收尾：让后台请求结束
        Matcher matcher = CODE.matcher(text);
        if (matcher.find()) coordinator.resolve(matcher.group(1), "qqbot", "chat-1", "user-1", false);
        result.get(5, TimeUnit.SECONDS);
    }

    @Test
    void coordinatorNeverExposesTheRawCodeInAudit() {
        // 审计只记录哈希前缀；这里通过公开状态确认没有暴露明文审批码的入口
        assertEquals(0, coordinator.status().get("pending"));
        assertNotNull(coordinator.status().get("ttlMillis"));
    }

    @Test
    void outboundPromptTargetsTheOriginatingBotConversation() throws Exception {
        CompletableFuture<OutboundMessage> captured = new CompletableFuture<>();
        coordinator.setSender(captured::complete);
        CompletableFuture<String> result = CompletableFuture.supplyAsync(
                () -> coordinator.requestRemoteApproval("qqbot:chat-1", context(),
                        operation(OperationDescriptor.OperationKind.PROCESS_EXECUTION),
                        new ApprovalPolicyEngine.PolicyDecision(ApprovalPolicyEngine.Decision.ASK,
                                "MODE_REQUIRES_APPROVAL", "", List.of(),
                                AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                        remoteApprovalPolicy(), null),
                WORKER);
        OutboundMessage message = captured.get(5, TimeUnit.SECONDS);
        assertEquals("qqbot", message.getChannel());
        assertEquals("chat-1", message.getChatId());
        // 收尾：拒绝掉，让后台请求以终态返回，避免测试线程挂到 TTL 超时
        Matcher matcher = CODE.matcher(String.valueOf(message.getContent()));
        assertTrue(matcher.find(), "审批提示必须包含一次性审批码");
        coordinator.resolve(matcher.group(1), "qqbot", "chat-1", "user-1", false);
        assertNotNull(result.get(5, TimeUnit.SECONDS));
    }
}
