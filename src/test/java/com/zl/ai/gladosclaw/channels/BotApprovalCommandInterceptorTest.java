package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.ApprovalPolicyEngine;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.RemoteApprovalCoordinator;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-S06：审批命令在通道入口被消费，模型无法生成或自批准；
 * 只有已配对且属于 ownerIds / allowFrom 的身份可以审批。
 */
class BotApprovalCommandInterceptorTest {

    private static final Pattern CODE = Pattern.compile("/approve\\s+([A-Z0-9]{4,32})");
    private static final ExecutorService WORKER = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "interceptor-test");
        thread.setDaemon(true);
        return thread;
    });

    @TempDir
    Path workspace;

    private final RemoteApprovalCoordinator coordinator = RemoteApprovalCoordinator.getInstance();

    /** 每个测试独立的工作空间与配对存储，避免用例之间互相污染配对状态。 */
    private PairingStore pairingStore;

    @BeforeEach
    void setUp() {
        pairingStore = new PairingStore(workspace.toString());
    }

    @AfterEach
    void tearDown() {
        coordinator.clear();
        coordinator.setSender(null);
        coordinator.setTtlMillis(RemoteApprovalCoordinator.DEFAULT_TTL_MILLIS);
    }

    private void pair(String channel, String user) {
        PairingStore.PairingChallenge challenge = pairingStore.issue(channel, user);
        assertTrue(challenge.newlyIssued());
        PairingStore.ApprovalResult result = pairingStore.approve(channel, challenge.code(), "operator");
        assertTrue(result.approved());
    }

    @Test
    void nonApprovalMessageIsPassedThroughUntouched() {
        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "user-1", "chat-1", "帮我看看这个文件",
                Map.of("ownerIds", List.of("user-1")), List.of(), pairingStore);
        assertFalse(result.handled(), "普通消息必须继续走 Agent，不能被拦截器吞掉");
    }

    @Test
    void commandLookingMessageFromUntrustedSenderNeverReachesTheAgent() {
        // 未配对用户尝试审批：既不能生效，也不允许变成一次普通对话
        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "intruder", "chat-1", "/approve ABCD1234",
                Map.of("ownerIds", List.of("alice")), List.of(), pairingStore);
        assertTrue(result.handled());
        assertTrue(result.reply().contains("审批权限"));
    }

    @Test
    void pairedButNotOwnerCannotApprove() {
        pair("qqbot", "bob");
        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "bob", "chat-1", "/approve ABCD1234",
                Map.of("ownerIds", List.of("alice")), List.of(), pairingStore);
        assertTrue(result.handled());
        assertTrue(result.reply().contains("审批权限"), "已配对但非 owner 仍不得审批");
    }

    @Test
    void ownerButNotPairedCannotApprove() {
        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "alice", "chat-1", "/approve ABCD1234",
                Map.of("ownerIds", List.of("alice")), List.of(), pairingStore);
        assertTrue(result.handled());
        assertTrue(result.reply().contains("审批权限"), "未配对不得审批，配对是硬前提");
    }

    @Test
    void allowFromMemberWhoIsPairedCanApprove() {
        pair("qqbot", "carol");
        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "carol", "chat-1", "/deny ABCD1234",
                Map.of(), List.of("carol"), pairingStore);
        assertTrue(result.handled());
        // 命令被识别为审批命令（码无效），但身份校验已通过
        assertTrue(result.reply().contains("审批码无效"));
    }

    @Test
    void malformedCommandIsNotTreatedAsApproval() {
        pair("qqbot", "alice");
        Map<String, Object> settings = Map.of("ownerIds", List.of("alice"));
        for (String content : List.of("/approve", "/approve ", "/approve abc", "approve ABCD1234",
                "/approve ABCD1234 extra", "/unknown ABCD1234")) {
            assertFalse(BotApprovalCommandInterceptor.intercept(
                            "qqbot", "alice", "chat-1", content, settings, List.of(), pairingStore).handled(),
                    "非审批命令格式不得被拦截: " + content);
        }
    }

    @Test
    void approvedCommandResolvesThePendingRequestAndNeverReachesTheAgent() throws Exception {
        pair("qqbot", "alice");
        Map<String, Object> settings = Map.of("ownerIds", List.of("alice"));

        CompletableFuture<String> prompt = new CompletableFuture<>();
        coordinator.setSender(message -> prompt.complete(String.valueOf(message.getContent())));
        CompletableFuture<String> decision = CompletableFuture.supplyAsync(
                () -> coordinator.requestRemoteApproval("qqbot:chat-1", context(),
                        OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                                .path(workspace.resolve("out.txt").toString()).read(true).write(true)
                                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build(),
                        new ApprovalPolicyEngine.PolicyDecision(ApprovalPolicyEngine.Decision.ASK,
                                "MODE_REQUIRES_APPROVAL", "", List.of(),
                                AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                        remoteApprovalPolicy(), null),
                WORKER);

        Matcher matcher = CODE.matcher(prompt.get(5, TimeUnit.SECONDS));
        assertTrue(matcher.find());
        String code = matcher.group(1);

        BotApprovalCommandInterceptor.Result result = BotApprovalCommandInterceptor.intercept(
                "qqbot", "alice", "chat-1", "/approve " + code, settings, List.of(), pairingStore);
        assertTrue(result.handled(), "审批命令必须被入口消费，绝不进入 Agent");
        assertTrue(result.reply().contains("已批准"));
        assertNull(decision.get(5, TimeUnit.SECONDS), "批准后操作放行");
    }

    @Test
    void wrongSenderInTheSameChatCannotApproveSomeoneElsesRequest() throws Exception {
        pair("qqbot", "alice");
        pair("qqbot", "bob");
        Map<String, Object> settings = Map.of("ownerIds", List.of("alice", "bob"));

        CompletableFuture<String> prompt = new CompletableFuture<>();
        coordinator.setSender(message -> prompt.complete(String.valueOf(message.getContent())));
        coordinator.setTtlMillis(400);
        CompletableFuture<String> decision = CompletableFuture.supplyAsync(
                () -> coordinator.requestRemoteApproval("qqbot:chat-1", context(),
                        OperationDescriptor.builder("exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                                .path(workspace.resolve("out.txt").toString()).read(true).write(true)
                                .withinWorkspace(true).risk(OperationDescriptor.Risk.NORMAL).build(),
                        new ApprovalPolicyEngine.PolicyDecision(ApprovalPolicyEngine.Decision.ASK,
                                "MODE_REQUIRES_APPROVAL", "", List.of(),
                                AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()),
                        remoteApprovalPolicy(), null),
                WORKER);

        Matcher matcher = CODE.matcher(prompt.get(5, TimeUnit.SECONDS));
        assertTrue(matcher.find());
        String code = matcher.group(1);

        // 同群里另一个同样合格的 owner 也不能替别人批准
        BotApprovalCommandInterceptor.Result hijack = BotApprovalCommandInterceptor.intercept(
                "qqbot", "bob", "chat-1", "/approve " + code, settings, List.of(), pairingStore);
        assertTrue(hijack.handled());
        assertNotNull(decision.get(5, TimeUnit.SECONDS), "换人批准必须失败");
    }

    private ChannelSecurityPolicy remoteApprovalPolicy() {
        ChannelSecurityPolicy policy = ChannelSecurityPolicy.remoteSafeDefault();
        policy.setApprovalFallback(ChannelSecurityPolicy.ApprovalFallback.REMOTE_APPROVAL);
        return policy;
    }

    /**
     * 发起请求的上下文：actor 形如 {@code <channel>:<senderId>}，与 MessageRouter
     * 绑定的权威上下文同口径。发送者必须是 alice——审批绑定 sender，换人即失败。
     */
    private AgentExecutionContext context() {
        ToolInvocationPolicy invocation = new ToolInvocationPolicy(
                Set.of(), Set.of(), true, true, null,
                AgentSecurityConfig.ApprovalMode.AUTO,
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, "v3", remoteApprovalPolicy());
        return new AgentExecutionContext(Mockito.mock(LLMProvider.class),
                "test-provider", "test-model", 10, 4096, 32768, false, 0.7, 1,
                null, HookDispatcher.noop(), 1L, new CancellationToken(), invocation,
                "exec-1", "", "root-1", "qqbot:alice", "instance:default", "", "qqbot:chat-1");
    }
}
