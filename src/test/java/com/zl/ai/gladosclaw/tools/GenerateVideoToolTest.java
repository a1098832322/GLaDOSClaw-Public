package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * generate_video 工具单元测试（VGI-14/15/16/17/18）。
 *
 * <p>覆盖：文生视频产出引用+成本+时长锚点、视频/图片 reference 解析（指代消解）、
 * 成本阈值自动放行 vs 走审批、空 prompt/时长越界拒绝、引用失效拦截。</p>
 */
@DisplayName("GenerateVideoTool 生视频工具测试")
class GenerateVideoToolTest {

    /** 最小 MP4 ftyp 盒（只做魔数校验）。 */
    private static final byte[] MP4 = {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    @TempDir
    Path workspace;

    private Config config;
    private VideoGenerationService videoService;
    private GeneratedVideoStore videoStore;
    private GeneratedImageStore imageStore;
    private RecordingOwnership ownership;

    @BeforeEach
    void setUp() {
        config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        videoService = mock(VideoGenerationService.class);
        ownership = new RecordingOwnership();
        videoStore = new GeneratedVideoStore(workspace.toString(), ownership);
        imageStore = new GeneratedImageStore(workspace.toString(), ownership);
    }

    private GenerateVideoTool tool(double autoApproveCost, SecurityApprovalService approvals) {
        GenerateVideoTool tool = new GenerateVideoTool(config, null, videoService, videoStore, imageStore);
        if (autoApproveCost >= 0) config.getAgent().setVideoAutoApproveCost(autoApproveCost);
        if (approvals != null) tool.setApprovalService(approvals);
        tool.setApprovalSessionKey("web:t");
        tool.setApprovalExecutionContext(context());
        tool.setExecutionContext(context());
        tool.setExecutionWorkspace(workspace.toString());
        return tool;
    }

    private AgentExecutionContext context() {
        return new AgentExecutionContext(TEST_PROVIDER, "test", "test-model", 2, 1024,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null, HookDispatcher.noop(), 1,
                new CancellationToken(), ToolInvocationPolicy.permissive(), "root-1", "", "root-1")
                .withModelSnapshot("test-model", true);
    }

    private VideoGenerationResult oneVideoResult(String model, Double totalCost) {
        return new VideoGenerationResult(
                List.of(new VideoGenerationResult.VideoOutput("video/mp4", b64(MP4), 5, 30)),
                model, totalCost);
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static final class RecordingOwnership implements GeneratedImageOwnership {
        final Map<String, String> owners = new java.util.concurrent.ConcurrentHashMap<>();
        final List<String> calls = new java.util.ArrayList<>();

        @Override
        public void record(String relativePath, String owner, String originalName) {
            calls.add(relativePath);
            owners.put(relativePath, owner);
        }
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("文生视频：返回引用+模型+时长+成本锚点，产物落盘并登记归属")
    void t2vReturnsReferenceCostAndAnchor() {
        when(videoService.estimateCost(any())).thenReturn(0.3);
        when(videoService.generate(any())).thenReturn(oneVideoResult("wan3.0-video", 0.3));
        SecurityApprovalService approvals = mock(SecurityApprovalService.class);
        GenerateVideoTool tool = tool(100.0, approvals);

        String result = tool.execute(Map.of("prompt", "一只橘猫在奔跑", "duration", 5));

        assertTrue(result.startsWith("已生成视频"), result);
        assertTrue(result.contains("wan3.0-video"), result);
        assertTrue(result.contains("时长 5 秒"), result);
        assertTrue(result.contains("引用: uploads/generated-videos/"), result);
        assertTrue(result.contains("预估 ¥0.30"), result);

        List<GeneratedVideo> produced = tool.drainGeneratedVideos();
        assertEquals(1, produced.size());
        assertTrue(produced.get(0).videoReference().startsWith("uploads/generated-videos/"));
        assertEquals("wan3.0-video", produced.get(0).model());
        assertEquals(0.3, produced.get(0).cost(), 1e-9);
        assertEquals(5, produced.get(0).durationSeconds());
        assertEquals(30, produced.get(0).fps());
        assertTrue(Files.exists(workspace.resolve(produced.get(0).videoReference())));
        assertTrue(ownership.calls.contains(produced.get(0).videoReference()));
        verify(approvals).recordAutoAllowed(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("视频 reference 解析为 VIDEO 媒体（视频编辑指代消解）")
    void videoReferenceResolvesToVideoMedia() {
        GeneratedVideoStore.StoredVideo prior = videoStore.store("video/mp4", b64(MP4), "local:default");
        when(videoService.estimateCost(any())).thenReturn(0.3);
        when(videoService.generate(any())).thenReturn(oneVideoResult("wan3.0-video", 0.3));
        GenerateVideoTool tool = tool(100.0, mock(SecurityApprovalService.class));

        tool.execute(Map.of("prompt", "整体转为油画风格", "reference", prior.reference()));

        ArgumentCaptor<VideoGenerationRequest> captor = ArgumentCaptor.forClass(VideoGenerationRequest.class);
        verify(videoService).generate(captor.capture());
        VideoGenerationRequest request = captor.getValue();
        assertEquals(1, request.getMedia().size());
        assertEquals(VideoGenerationRequest.MediaKind.VIDEO, request.getMedia().get(0).getKind());
        assertTrue(request.getMedia().get(0).hasBase64());
        assertEquals("video_edit", request.capability());
    }

    @Test
    @DisplayName("图片 reference 解析为 FIRST_FRAME 媒体（图生视频）")
    void imageReferenceResolvesToFirstFrame() {
        GeneratedImageStore.StoredImage prior = imageStore.store("image/png", b64(PNG), "local:default");
        when(videoService.estimateCost(any())).thenReturn(0.3);
        when(videoService.generate(any())).thenReturn(oneVideoResult("wan3.0-video", 0.3));
        GenerateVideoTool tool = tool(100.0, mock(SecurityApprovalService.class));

        tool.execute(Map.of("prompt", "画面缓慢推进", "reference", prior.reference()));

        ArgumentCaptor<VideoGenerationRequest> captor = ArgumentCaptor.forClass(VideoGenerationRequest.class);
        verify(videoService).generate(captor.capture());
        VideoGenerationRequest request = captor.getValue();
        assertEquals(1, request.getMedia().size());
        assertEquals(VideoGenerationRequest.MediaKind.FIRST_FRAME, request.getMedia().get(0).getKind());
        assertEquals("i2v", request.capability());
    }

    @Test
    @DisplayName("引用失效时给可读错误，不发上游请求")
    void invalidReferenceFailsBeforeGeneration() {
        when(videoService.estimateCost(any())).thenReturn(0.3);
        GenerateVideoTool tool = tool(100.0, mock(SecurityApprovalService.class));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                tool.execute(Map.of("prompt", "改一下", "reference", "uploads/generated-videos/missing.mp4")));
        assertTrue(error.getMessage().contains("不存在") || error.getMessage().contains("无效"), error.getMessage());
        verify(videoService, never()).generate(any());
    }

    @Test
    @DisplayName("空 prompt 与时长越界直接拒绝")
    void rejectsEmptyPromptAndOutOfRangeDuration() {
        GenerateVideoTool tool = tool(100.0, mock(SecurityApprovalService.class));

        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("duration", 5)));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("prompt", "   ")));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("prompt", "a cat", "duration", 999)));
    }

    @Test
    @DisplayName("阈值 0（默认）走人工确认路径，FULL_AUTO 下放行")
    void zeroThresholdGoesThroughApprovalCheck() {
        when(videoService.estimateCost(any())).thenReturn(0.3);
        when(videoService.generate(any())).thenReturn(oneVideoResult("wan3.0-video", 0.3));
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setApprovalMode(AgentSecurityConfig.ApprovalMode.FULL_AUTO);
        GenerateVideoTool tool = tool(0.0, approvals);

        String result = tool.execute(Map.of("prompt", "一只猫"));
        assertTrue(result.startsWith("已生成视频"), result);
    }

    // ==================== 桩 ====================

    private static final byte[] PNG = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};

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
