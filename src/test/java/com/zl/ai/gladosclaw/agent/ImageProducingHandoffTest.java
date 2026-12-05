package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.MaintenanceScope;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.tools.GeneratedImage;
import com.zl.ai.gladosclaw.tools.ToolCapability;
import com.zl.ai.gladosclaw.tools.ToolInvocationPolicy;
import com.zl.ai.gladosclaw.tools.ImageProducingTool;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolException;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生图产出物的 worker→提交阶段交接测试。
 *
 * <p>{@code ParallelToolCallScheduler} 的契约是 worker 线程只返回结果字符串、
 * 不写消息列表，因此生图工具在 worker 线程登记产出物，由提交阶段用
 * {@code takeGeneratedImages} 取走（取走即删除）。前端 IMAGE 事件与 assistant
 * 消息上的图片都来自这里——交接漏了就会出现"生成了但对话里没有图"。</p>
 */
@DisplayName("生图产出物交接测试")
class ImageProducingHandoffTest {

    /** 模拟 generate_image：执行时登记产出物，并在下一次调用前不得残留。 */
    private static final class FakeImageTool implements Tool, ImageProducingTool {
        private final ThreadLocal<List<GeneratedImage>> produced = new ThreadLocal<>();
        private final List<GeneratedImage> nextResult = new ArrayList<>();
        private int calls = 0;

        @Override public String name() { return "generate_image"; }
        @Override public String description() { return "fake"; }
        @Override public Map<String, Object> parameters() {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("type", "object");
            return params;
        }

        @Override public String execute(Map<String, Object> args) throws ToolException {
            calls++;
            if (nextResult.isEmpty()) return "已生成 1 张图片（模型 seedream-5.0）";
            produced.set(new ArrayList<>(nextResult));
            nextResult.clear();
            return "已生成 1 张图片（模型 seedream-5.0）";
        }

        @Override public List<GeneratedImage> drainGeneratedImages() {
            List<GeneratedImage> images = produced.get();
            produced.remove();
            return images == null ? List.of() : images;
        }

        void enqueue(GeneratedImage image) { nextResult.add(image); }
        int callCount() { return calls; }
    }

    private static ToolCall call(String id) {
        return new ToolCall(id, "generate_image", Map.of("prompt", "一只猫"));
    }

    @Test
    @DisplayName("成功的调用把生成图交给提交阶段；取走即清空")
    void successfulCallHandsOffImages() {
        FakeImageTool tool = new FakeImageTool();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        ToolInvocationService service = new ToolInvocationService(registry);

        GeneratedImage image = new GeneratedImage("uploads/generated-images/fake.png", "seedream-5.0", 0.02);
        tool.enqueue(image);

        String result = service.execute(call("tc-1"), "web:t", null, null, null, null);
        assertTrue(result.startsWith("已生成"), result);

        List<GeneratedImage> taken = service.takeGeneratedImages("tc-1");
        assertEquals(1, taken.size());
        assertEquals("seedream-5.0", taken.get(0).model());
        assertEquals(0.02, taken.get(0).cost(), 1e-9);
        assertEquals("uploads/generated-images/fake.png", taken.get(0).imageReference());
        // 取走即删除：再次取走为空，避免同一张图重复挂到两轮消息上
        assertEquals(List.of(), service.takeGeneratedImages("tc-1"));
    }

    @Test
    @DisplayName("未产生图片的调用不登记产出物（失败/未调用生图时不得凭空多出图片）")
    void callWithoutImagesRegistersNothing() {
        FakeImageTool tool = new FakeImageTool();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        ToolInvocationService service = new ToolInvocationService(registry);

        service.execute(call("tc-2"), "web:t", null, null, null, null);
        assertEquals(List.of(), service.takeGeneratedImages("tc-2"));
        assertEquals(1, tool.callCount());
    }

    // ==================== BUG-IMG-001 回归：工具能力声明与安全门禁 ====================

    @Test
    @DisplayName("generate_image 能力已声明：外部副作用、不声明取消与幂等")
    void generateImageCapabilityIsDeclared() {
        ToolCapability capability = ToolCapability.forBuiltIn("generate_image");

        assertTrue(capability.declared(), "未声明能力会让工具在安全门禁处被直接拒绝（BUG-IMG-001）");
        assertEquals(ToolCapability.SideEffectType.EXTERNAL, capability.sideEffectType());
        assertEquals(ToolCapability.NetworkBehavior.EXTERNAL, capability.networkBehavior());
        assertTrue(capability.capabilities().contains("network"));
        assertTrue(capability.capabilities().contains("external-send"));
        // 生图会向外部/本地服务发送 prompt 与参考图并可能计费，绝不能按只读放行
        assertNotEquals(ToolCapability.SideEffectType.READ_ONLY, capability.sideEffectType());
        // 取消无法可靠中止底层生图、重试会重复生成并产生重复费用
        assertFalse(capability.supportsCancellation());
        assertFalse(capability.supportsIdempotency());
    }

    @Test
    @DisplayName("注册路径取到已声明的能力（注册名即 forBuiltIn 的键）")
    void registeredCapabilityComesFromDeclaration() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new FakeImageTool());

        ToolCapability capability = registry.capabilityOf("generate_image");
        assertTrue(capability.declared());
        assertEquals(ToolCapability.SideEffectType.EXTERNAL, capability.sideEffectType());
    }

    @Test
    @DisplayName("能力声明后对话内不再被“能力未声明”拒绝，工具正常执行并交回图片")
    void declaredCapabilityExecutesAndHandsOff() {
        FakeImageTool tool = new FakeImageTool();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        ToolInvocationService service = new ToolInvocationService(registry);
        SecurityApprovalService approvals = new SecurityApprovalService();
        // FULL_AUTO 让本轮不弹审批卡，聚焦"能力门禁是否放行到执行"
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        service.setSecurityApprovalService(approvals);

        tool.enqueue(new GeneratedImage("uploads/generated-images/fake.png", "seedream-5.0", 0.02));
        String result = service.execute(call("tc-3"), "web:t", null, context("root-3"), null, null);

        assertFalse(result.contains("工具能力未声明"), result);
        assertTrue(result.startsWith("已生成"), result);
        assertEquals(1, tool.callCount());
        assertEquals(1, service.takeGeneratedImages("tc-3").size());
    }

    @Test
    @DisplayName("安全门禁拒绝时不执行工具（不发出生图请求、不产生图片）")
    void denialBlocksBeforeToolExecution() {
        FakeImageTool tool = new FakeImageTool();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        ToolInvocationService service = new ToolInvocationService(registry);

        SecurityApprovalService approvals = new SecurityApprovalService();
        // 系统维护范围是硬闸门：即使 FULL_AUTO 也不能放行范围外的网络操作
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        approvals.getMaintenanceRegistry().registerTask("heartbeat",
                MaintenanceScope.systemMaintenance("heartbeat", System.getProperty("java.io.tmpdir")));
        approvals.getMaintenanceRegistry().registerRoot("root-4",
                MaintenanceScope.systemMaintenance("heartbeat", System.getProperty("java.io.tmpdir")));
        service.setSecurityApprovalService(approvals);

        tool.enqueue(new GeneratedImage("uploads/generated-images/fake.png", "seedream-5.0", 0.02));
        String result = service.execute(call("tc-4"), "web:t", null, context("root-4"), null, null);

        assertTrue(result.startsWith("Error: "), result);
        assertTrue(result.contains("MAINTENANCE"), result);
        assertEquals(0, tool.callCount(), "被拒绝的调用不得执行工具，也就不会发出外部生图请求");
        assertEquals(List.of(), service.takeGeneratedImages("tc-4"));
    }

    /** 与 MaintenanceScopePolicyTest 同一套执行上下文构造方式。 */
    private static AgentExecutionContext context(String rootExecutionId) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 2, 1024,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null, HookDispatcher.noop(), 1,
                new CancellationToken(), ToolInvocationPolicy.permissive(), rootExecutionId, "",
                rootExecutionId);
    }

    private static final LLMProvider TEST_PROVIDER = new LLMProvider() {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDefaultModel() { return "test-model"; }

        @Override
        public String getName() { return "test"; }
    };
}
