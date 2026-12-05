package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentConstants;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.hooks.HookDispatcher;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * generate_video 的 model 参数与视频模型清单提示（WT-01）。
 */
@DisplayName("GenerateVideoTool model 参数")
class GenerateVideoToolModelParamTest {

    private static final byte[] MP4 = {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    @TempDir
    Path workspace;

    private Config config;
    private VideoGenerationService videoService;
    private GenerateVideoTool tool;

    @BeforeEach
    void setUp() {
        config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        config.getAgent().setVideoAutoApproveCost(100.0);
        videoService = mock(VideoGenerationService.class);
        tool = new GenerateVideoTool(config, null, videoService,
                new GeneratedVideoStore(workspace.toString(), null),
                new GeneratedImageStore(workspace.toString(), null));
        tool.setApprovalSessionKey("web:t");
        tool.setApprovalExecutionContext(context());
        tool.setExecutionContext(context());
        tool.setExecutionWorkspace(workspace.toString());
    }

    private static AgentExecutionContext context() {
        return new AgentExecutionContext(mock(LLMProvider.class), "test", "test-model", 2, 1024,
                AgentConstants.DEFAULT_CONTEXT_WINDOW, false, 0.3, 1, null,
                HookDispatcher.noop(), 1, new CancellationToken(),
                ToolInvocationPolicy.permissive(), "root-1", "", "root-1")
                .withModelSnapshot("test-model", true);
    }

    @Test
    @DisplayName("parameters 暴露可选 model 参数")
    @SuppressWarnings("unchecked")
    void parametersExposeModel() {
        Map<String, Object> parameters = tool.parameters();
        Map<String, Object> properties = (Map<String, Object>) parameters.get("properties");
        assertTrue(properties.containsKey("model"));
    }

    @Test
    @DisplayName("description 追加视频模型清单（含集成 id/能力/异步）")
    void descriptionContainsCatalog() {
        when(videoService.listVideoModels()).thenReturn(List.of(
                new VideoGenerationService.VideoModelInfo("integration-video", "集成视频",
                        "集成视频", List.of("t2v", "i2v"), "declarative",
                        null, true, true)));

        String description = tool.description();

        assertTrue(description.contains("integration-video"), description);
        assertTrue(description.contains("图生视频"), description);
        assertTrue(description.contains("·异步"), description);
    }

    @Test
    @DisplayName("execute 把 model 参数写入请求")
    void executePassesModel() throws Exception {
        when(videoService.estimateCost(any())).thenReturn(0.1);
        when(videoService.generate(any())).thenReturn(new VideoGenerationResult(
                List.of(new VideoGenerationResult.VideoOutput("video/mp4",
                        Base64.getEncoder().encodeToString(MP4))),
                "integration-video", null));

        tool.execute(Map.of("prompt", "一只橘猫在奔跑", "model", "integration-video"));

        ArgumentCaptor<VideoGenerationRequest> captor =
                ArgumentCaptor.forClass(VideoGenerationRequest.class);
        verify(videoService).generate(captor.capture());
        assertEquals("integration-video", captor.getValue().getModelName());
    }

    @Test
    void imageReferenceUsesTheBoundReferenceRole() throws Exception {
        var definition = new com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition();
        definition.setType("video");
        var catalog = new com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog(config.getModels());
        com.zl.ai.gladosclaw.providers.media.MediaAdapterModels.apply(definition,
                catalog.bind("builtin-video-happyhorse-r2v", "generate", "video"));
        when(videoService.definitionByName("reference-model")).thenReturn(definition);
        when(videoService.estimateCost(any())).thenReturn(0.1);
        when(videoService.generate(any())).thenReturn(new VideoGenerationResult(
                List.of(new VideoGenerationResult.VideoOutput("video/mp4", Base64.getEncoder().encodeToString(MP4))), "reference-model", null));
        var store = new GeneratedImageStore(workspace.toString(), null);
        var image = store.store("image/png", "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "local:default");
        tool.execute(Map.of("prompt", "test", "model", "reference-model", "reference", image.reference()));
        var captor = ArgumentCaptor.forClass(VideoGenerationRequest.class);
        verify(videoService).generate(captor.capture());
        assertEquals(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, captor.getValue().getMedia().get(0).getKind());
        assertEquals("r2v", captor.getValue().capability());
    }
}
