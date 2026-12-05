package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * generate_image 工具单元测试（IGF-01/03/07/11/12）。
 *
 * <p>覆盖：T2I 产出引用+成本+锚点、I2I reference 解析、n/prompt 校验、
 * 成本阈值自动放行 vs 走审批、主模型不支持 vision 时的识图降级转述。</p>
 */
@DisplayName("GenerateImageTool 生图工具测试")
class GenerateImageToolTest {

    /** 最小 PNG 头（只做魔数校验，不需要完整可解码图片）。 */
    private static final byte[] PNG = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};

    @TempDir
    Path workspace;

    private Config config;
    private ImageGenerationService imageService;
    private GeneratedImageStore imageStore;
    private VisionModelRouter visionRouter;
    private RecordingOwnership ownership;

    @BeforeEach
    void setUp() {
        config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        imageService = mock(ImageGenerationService.class);
        ownership = new RecordingOwnership();
        imageStore = new GeneratedImageStore(workspace.toString(), ownership);
        visionRouter = mock(VisionModelRouter.class);
    }

    private GenerateImageTool tool(boolean vision, double autoApproveCost, SecurityApprovalService approvals) {
        return tool(vision, autoApproveCost, approvals, context(vision));
    }

    private GenerateImageTool tool(boolean vision, double autoApproveCost,
                                   SecurityApprovalService approvals, AgentExecutionContext ctx) {
        // 报价默认由 estimateCost 反推：有单价 = 确定预估。旧用例（只桩 estimateCost）
        // 因此保持原语义；费用未知的用例在调用后覆盖这一次桩。
        when(imageService.quoteCost(any())).thenAnswer(invocation -> {
            Double amount = imageService.estimateCost(invocation.getArgument(0));
            return amount == null ? CostQuote.unknown("模型未配置单价")
                    : CostQuote.estimate(amount, "单价 ¥" + amount + " × 1 张");
        });
        GenerateImageTool tool = new GenerateImageTool(config, null, imageService, imageStore, visionRouter);
        if (autoApproveCost >= 0) {
            config.getAgent().setImageAutoApproveCost(autoApproveCost);
        }
        if (approvals != null) tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:t");
        tool.setApprovalExecutionContext(ctx);
        tool.setExecutionContext(ctx);
        tool.setExecutionWorkspace(workspace.toString());
        return tool;
    }

    private AgentExecutionContext context(boolean vision) {
        return context(vision, ToolInvocationPolicy.permissive());
    }

    /** 带显式审批模式快照的执行上下文（费用裁决读的正是这份快照）。 */
    private AgentExecutionContext context(boolean vision, AgentSecurityConfig.ApprovalMode mode) {
        return context(vision, new ToolInvocationPolicy(Set.of(), Set.of(), true, true, null,
                mode, AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY, "policy-v1"));
    }

    private AgentExecutionContext context(boolean vision, ToolInvocationPolicy policy) {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 2, 1024,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null, HookDispatcher.noop(), 1,
                new CancellationToken(), policy, "root-1", "", "root-1")
                .withModelSnapshot("test-model", vision);
    }

    /**
     * 覆盖默认报价桩：模型未配单价 + 云端 → 费用未知且需人工确认。
     *
     * <p>用 {@code doReturn} 而非 {@code when(...).thenReturn(...)}：默认桩是
     * {@code thenAnswer}，重桩时会被求值，嵌套调用会打乱 Mockito 的桩状态。</p>
     */
    private void stubUnknownCost() {
        doReturn(CostQuote.unknown("模型未配置单价")).when(imageService).quoteCost(any());
        doReturn(true).when(imageService).requiresCostConfirmation(any());
    }

    private ImageGenerationResult oneImageResult(String model, Double totalCost) {
        return new ImageGenerationResult(
                List.of(new ImageGenerationResult.ImageOutput("image/png", b64(PNG))), model, totalCost);
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** 记登记调用的假归属表（不写盘）。 */
    private static final class RecordingOwnership implements GeneratedImageOwnership {
        final java.util.Map<String, String> owners = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.List<String> calls = new java.util.ArrayList<>();

        @Override
        public void record(String relativePath, String owner, String originalName) {
            calls.add(relativePath);
            owners.put(relativePath, owner);
        }
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("T2I：返回引用+模型+单张成本锚点，产出物与多模态图片双通道交接")
    void t2iGenerationReturnsReferenceCostAndAnchor() {
        when(imageService.estimateCost(any())).thenReturn(0.02);
        when(imageService.generate(any())).thenReturn(oneImageResult("seedream-5.0", 0.02));
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        GenerateImageTool tool = tool(true, 100.0, approvals);

        String result = tool.execute(Map.of("prompt", "一只橘猫坐在窗边"));

        assertTrue(result.startsWith("已生成"), result);
        assertTrue(result.contains("seedream-5.0"), result);
        assertTrue(result.contains("引用: uploads/generated-images/"), result);
        assertTrue(result.contains("单张预估 ¥0.02"), result);
        assertTrue(result.contains("reference"), result);

        // 产出物（挂 assistant 消息）：相对引用 + 模型 + 单张成本
        List<GeneratedImage> produced = tool.drainGeneratedImages();
        assertEquals(1, produced.size());
        assertTrue(produced.get(0).imageReference().startsWith("uploads/generated-images/"), produced.get(0).imageReference());
        assertEquals("seedream-5.0", produced.get(0).model());
        assertEquals(0.02, produced.get(0).cost(), 1e-9);
        // 文件真实落盘 + 登记归属
        assertTrue(Files.exists(workspace.resolve(produced.get(0).imageReference())));
        assertTrue(ownership.calls.contains(produced.get(0).imageReference()));

        // 多模态上下文（vision 主模型）：绝对路径进 ImageAttachingTool
        List<String> attached = tool.drainAttachedImages();
        assertEquals(1, attached.size());
        assertTrue(Path.of(attached.get(0)).isAbsolute(), attached.get(0));

        // 阈值内自动放行，记录自动放行审计而非弹卡
        verify(approvals).recordAutoAllowed(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("I2I：reference 解析回参考图，模型选型判为图生图")
    void i2iResolvesReferenceToReferenceImages() {
        GeneratedImageStore.StoredImage prior = imageStore.store("image/png", b64(PNG), "local:default");
        when(imageService.estimateCost(any())).thenReturn(0.02);
        when(imageService.generate(any())).thenReturn(oneImageResult("seedream-5.0", 0.02));
        GenerateImageTool tool = tool(true, 100.0, mock(SecurityApprovalService.class));

        String result = tool.execute(Map.of("prompt", "手部自然放松", "reference", prior.reference()));

        assertTrue(result.startsWith("已改"), result);
        ArgumentCaptor<ImageGenerationRequest> captor = ArgumentCaptor.forClass(ImageGenerationRequest.class);
        verify(imageService).generate(captor.capture());
        ImageGenerationRequest request = captor.getValue();
        assertTrue(request.isImageToImage(), "带 reference 应判为图生图");
        assertEquals(1, request.getReferenceImages().size());
        assertTrue(request.getReferenceImages().get(0).hasBase64());
    }

    @Test
    @DisplayName("引用失效时给可读错误，不发上游请求")
    void invalidReferenceFailsBeforeGeneration() {
        when(imageService.estimateCost(any())).thenReturn(0.02);
        GenerateImageTool tool = tool(true, 100.0, mock(SecurityApprovalService.class));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                tool.execute(Map.of("prompt", "改一下", "reference", "uploads/generated-images/missing.png")));
        assertTrue(error.getMessage().contains("不存在") || error.getMessage().contains("无效"), error.getMessage());
        verify(imageService, never()).generate(any());
    }

    @Test
    @DisplayName("n 越界与空 prompt 直接拒绝")
    void rejectsOutOfRangeCountAndEmptyPrompt() {
        GenerateImageTool tool = tool(true, 100.0, mock(SecurityApprovalService.class));

        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("prompt", "a cat", "n", 7)));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("n", 2)));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("prompt", "   ")));
    }

    @Test
    @DisplayName("阈值 0（默认）走人工确认路径，FULL_AUTO 下放行不弹卡")
    void zeroThresholdGoesThroughApprovalCheck() {
        when(imageService.estimateCost(any())).thenReturn(0.02);
        when(imageService.generate(any())).thenReturn(oneImageResult("seedream-5.0", 0.02));
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        GenerateImageTool tool = tool(true, 0.0, approvals);

        String result = tool.execute(Map.of("prompt", "一只猫"));
        assertTrue(result.startsWith("已生成"), result);
    }

    @Test
    @DisplayName("费用未知 + FULL_AUTO：拒绝执行并给补救方式，绝不静默按 0 放行")
    void unknownCostUnderFullAutoIsRefused() {
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        GenerateImageTool tool = tool(true, 100.0, approvals,
                context(true, AgentSecurityConfig.ApprovalMode.FULL_AUTO));
        stubUnknownCost();

        SecurityException error = assertThrows(SecurityException.class,
                () -> tool.execute(Map.of("prompt", "一只猫")));

        assertTrue(error.getMessage().contains("费用未知"), error.getMessage());
        assertTrue(error.getMessage().contains("FULL_AUTO"), error.getMessage());
        assertTrue(error.getMessage().contains("配置单价"), error.getMessage());
        verify(imageService, never()).generate(any());
    }

    @Test
    @DisplayName("费用未知 + 非 FULL_AUTO：走人工确认卡，理由里写明支出无法预估")
    void unknownCostGoesThroughApprovalCard() {
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        when(approvals.requestOperation(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(SecurityApprovalService.ApprovalDecision.DENIED);
        // SMART 档已并入 AUTO「范围内自治」：AUTO 下外部网络请求（externalSideEffect）
        // 直接放行、不再走审批卡。要验证「费用未知仍需人工确认」的语义，须用 MANUAL 档，
        // 使网络请求进入 ASK 分支从而命中 requestOperation 审批卡。
        GenerateImageTool tool = tool(true, 100.0, approvals,
                context(true, AgentSecurityConfig.ApprovalMode.MANUAL));
        stubUnknownCost();

        SecurityException error = assertThrows(SecurityException.class,
                () -> tool.execute(Map.of("prompt", "一只猫")));
        assertFalse(error.getMessage().contains("FULL_AUTO"), error.getMessage());

        // 未知费用不得走阈值自动放行，而是带着「无法预估」的理由开卡
        verify(approvals, never()).recordAutoAllowed(any(), any(), any(), any());
        ArgumentCaptor<String> justification = ArgumentCaptor.forClass(String.class);
        verify(approvals).requestOperation(eq("web:t"), any(), any(), justification.capture(),
                any(), any(), any(), any(), any());
        assertTrue(justification.getValue().contains("费用未知"), justification.getValue());
        assertTrue(justification.getValue().contains("实际支出无法预估"), justification.getValue());
        verify(imageService, never()).generate(any());
    }

    @Test
    @DisplayName("已知费用 ≤ 阈值才自动放行；未知费用即使阈值很高也不放行")
    void knownCostWithinThresholdAutoAllowed() {
        when(imageService.estimateCost(any())).thenReturn(0.02);
        when(imageService.requiresCostConfirmation(any())).thenReturn(false);
        when(imageService.generate(any())).thenReturn(oneImageResult("seedream-5.0", 0.02));
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        GenerateImageTool tool = tool(true, 100.0, approvals);

        assertTrue(tool.execute(Map.of("prompt", "一只猫")).startsWith("已生成"));
        verify(approvals).recordAutoAllowed(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("主模型不支持 vision 时用识图模型转述生成图作为文字锚点（IGF-12）")
    void nonVisionModelTranscribesGeneratedImage() {
        config.getAgent().setVisionModel("vision-model");
        when(imageService.estimateCost(any())).thenReturn(0.02);
        when(imageService.generate(any())).thenReturn(oneImageResult("seedream-5.0", 0.02));

        LLMProvider visionProvider = mock(LLMProvider.class);
        when(visionProvider.chat(any(), any(), any(), any()))
                .thenReturn(new LLMResponse("一只橘猫坐在窗边，午后阳光"));
        when(visionRouter.resolve("vision-model"))
                .thenReturn(new VisionModelRouter.VisionRoute(visionProvider, "vision-model", "vision-1"));

        GenerateImageTool tool = tool(false, 100.0, mock(SecurityApprovalService.class));
        String result = tool.execute(Map.of("prompt", "一只橘猫"));

        assertTrue(result.contains("识图模型转述"), result);
        assertTrue(result.contains("一只橘猫坐在窗边"), result);
        // 非 vision 主模型不注入多模态图片
        assertEquals(List.of(), tool.drainAttachedImages());
    }

    // ==================== 桩 ====================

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
