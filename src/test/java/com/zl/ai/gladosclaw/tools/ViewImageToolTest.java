package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ViewImageTool} 单元测试。
 *
 * <p>覆盖：目录批量扫描与分批翻页、非图片过滤、glob 过滤、越界 offset、
 * 真·多模态通路（回传图片附件）、自动降级通路（识图模型缺失时的可操作提示）。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ViewImageToolTest</pre>
 */
@DisplayName("ViewImageTool 看图工具测试")
class ViewImageToolTest {

    @TempDir
    Path tempDir;

    // ==================== 测试夹具 ====================

    /** 写一张真实可解码的 PNG（宽高写进文件头，供工具读取尺寸）。 */
    private static void writePng(Path path, int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Files.createDirectories(path.getParent());
        ImageIO.write(image, "png", path.toFile());
    }

    /** 造一个主模型多模态、且已配好定义的 Config。 */
    private static Config visionCapableConfig() {
        Config config = Config.defaultConfig();
        config.getAgent().setModel("vision-main");
        config.getAgent().setVisionModel("");
        ModelsConfig.ModelDefinition def =
                new ModelsConfig.ModelDefinition("test-provider", "vision-main", 128000);
        def.setSupportsVision(true);
        config.getModels().getDefinitions().put("vision-main", def);
        return config;
    }

    /** 造一个主模型纯文本、且未配识图模型的 Config。 */
    private static Config textOnlyConfig() {
        Config config = Config.defaultConfig();
        config.getAgent().setModel("text-main");
        config.getAgent().setVisionModel("");
        ModelsConfig.ModelDefinition def =
                new ModelsConfig.ModelDefinition("test-provider", "text-main", 128000);
        def.setSupportsVision(false);
        config.getModels().getDefinitions().put("text-main", def);
        return config;
    }

    private static ViewImageTool tool(Config config) {
        return new ViewImageTool(config, null, null);
    }

    // ==================== 本轮 modelSelection 场景（MCH-07/08/09/10 + VRT-01/03/04/08） ====================

    /** 造一个「全局模型纯文本 + 已配置识图模型」的 Config。 */
    private static Config textOnlyGlobalWithVisionFallbackConfig() {
        Config config = Config.defaultConfig();
        config.getAgent().setModel("text-main");
        config.getAgent().setVisionModel("vision-helper");
        ModelsConfig.ModelDefinition def =
                new ModelsConfig.ModelDefinition("test-provider", "text-main", 128000);
        def.setSupportsVision(false);
        config.getModels().getDefinitions().put("text-main", def);
        return config;
    }

    /** 识图路由桩：vision-helper 登记名 → deepseek-v4-flash 实际 ID，独立 Provider。 */
    private static VisionModelRouter visionRouterOf(LLMProvider visionProvider) {
        VisionModelRouter router = mock(VisionModelRouter.class);
        when(router.resolve("vision-helper")).thenReturn(
                new VisionModelRouter.VisionRoute(visionProvider, "vision-helper", "deepseek-v4-flash"));
        return router;
    }

    @Test
    @DisplayName("本轮切到多模态模型：判定读上下文的登记名+视觉快照，不拿实际 ID 反查登记名键")
    void snapshot_decidesVisionWhenAliasDiffers() throws Exception {
        Path image = tempDir.resolve("shot.png");
        writePng(image, 10, 10);

        // 登记名 gpt-alias ≠ 实际 ID gpt-6.1-sol，定义支持视觉；全局模型纯文本。
        // 旧缺陷：supportsVision("gpt-6.1-sol") 反查登记名键必然 miss → 误判纯文本。
        Config config = textOnlyConfig();
        ModelsConfig.ModelDefinition visionDef =
                new ModelsConfig.ModelDefinition("test-provider", "gpt-6.1-sol", 128000);
        visionDef.setSupportsVision(true);
        config.getModels().getDefinitions().put("gpt-alias", visionDef);
        ViewImageTool tool = tool(config);
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "gpt-6.1-sol", 1, 128, 1L)
                .withModelSnapshot("gpt-alias", true));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("已直接加入本次对话"), "快照 true 应走真·多模态: " + result);
        assertEquals(List.of(image.toAbsolutePath().normalize().toString()), tool.drainAttachedImages());
    }

    @Test
    @DisplayName("本轮切到纯文本模型：降级文案显示本轮模型登记名，而非全局旧模型")
    void modelSelection_textOnlyContext_fallbackTextNamesContextModel() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        // 全局 agent.model 是多模态模型，但本轮 modelSelection 切到了 text-main
        ViewImageTool tool = tool(visionCapableConfig());
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "text-main", 1, 128, 1L)
                .withModelSnapshot("text-main", false));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("当前主模型 text-main 未标记为支持多模态"),
                "文案应反映本轮真实模型: " + result);
        assertFalse(result.contains("vision-main"), "不得再显示全局旧模型名: " + result);
        assertTrue(tool.drainAttachedImages().isEmpty());
    }

    @Test
    @DisplayName("识图回退用识图模型自己的 Provider 与实际 ID，绝不借主对话 Provider")
    void visionFallback_usesVisionModelOwnProvider() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        // GPT 主对话 + DeepSeek 识图模型（跨 Provider）：路由必须落在识图 Provider 上
        LLMProvider visionProvider = mock(LLMProvider.class);
        when(visionProvider.getName()).thenReturn("deepseek-provider");
        when(visionProvider.chat(anyList(), isNull(), eq("deepseek-v4-flash"), any()))
                .thenReturn(new LLMResponse("图里是一只猫"));

        ViewImageTool tool = new ViewImageTool(textOnlyGlobalWithVisionFallbackConfig(), null,
                visionRouterOf(visionProvider));
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "gpt-6.1-sol", 1, 128, 1L)
                .withModelSnapshot("gpt-6.1-sol", false));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("当前主模型 gpt-6.1-sol"), "降级文案应显示本轮模型: " + result);
        assertTrue(result.contains("图里是一只猫"), "应由识图模型自己的 Provider 完成转述: " + result);
        // VRT-06：chat 的 model 参数是实际模型 ID，不是登记名
        verify(visionProvider).chat(anyList(), isNull(), eq("deepseek-v4-flash"), any());
        verify(visionProvider, never()).chat(anyList(), any(), eq("vision-helper"), any());
    }

    @Test
    @DisplayName("识图模型登记名无定义：可读提示，不静默退回主 Provider")
    void visionModelDefinitionMissing_returnsReadableHint() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        VisionModelRouter router = mock(VisionModelRouter.class);
        when(router.resolve("vision-helper"))
                .thenThrow(new IllegalStateException("识图模型 vision-helper 未在模型管理登记，请检查「设置 → 识图模型」"));

        ViewImageTool tool = new ViewImageTool(textOnlyGlobalWithVisionFallbackConfig(), null, router);
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "text-main", 1, 128, 1L)
                .withModelSnapshot("text-main", false));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("无法查看图片"), "应给出可读提示: " + result);
        assertTrue(result.contains("未在模型管理登记"), "应说明原因: " + result);
        assertTrue(tool.drainAttachedImages().isEmpty());
    }

    @Test
    @DisplayName("无执行上下文：仍按全局 visionModel 解析独立识图 Provider（兜底不串路由）")
    void noContext_fallsBackToGlobalVisionRoute() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        LLMProvider visionProvider = mock(LLMProvider.class);
        when(visionProvider.getName()).thenReturn("deepseek-provider");
        when(visionProvider.chat(anyList(), isNull(), eq("deepseek-v4-flash"), any()))
                .thenReturn(new LLMResponse("后台转述结果"));

        ViewImageTool tool = new ViewImageTool(textOnlyGlobalWithVisionFallbackConfig(), null,
                visionRouterOf(visionProvider));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("后台转述结果"), "无上下文也应能转述: " + result);
        verify(visionProvider).chat(anyList(), isNull(), eq("deepseek-v4-flash"), any());
    }

    @Test
    @DisplayName("路由解析器未接线：可读提示，禁止回退主 Provider 发识图模型名")
    void routerMissing_returnsReadableHint() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        // 旧构造路径（第三参 null）：必须可读失败，绝不出现「主 Provider + 识图模型名」
        ViewImageTool tool = tool(textOnlyGlobalWithVisionFallbackConfig());
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "text-main", 1, 128, 1L)
                .withModelSnapshot("text-main", false));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("无法查看图片"), "应给出可读提示: " + result);
        assertTrue(result.contains("识图模型路由未就绪"), "应说明路由未就绪: " + result);
        assertFalse(result.contains("图里是一只猫"));
    }

    @Test
    @DisplayName("Provider 已被关闭：返回人话提示，不透出 LLM provider is closed 原始异常")
    void providerClosed_returnsReadableHint() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        LLMProvider visionProvider = mock(LLMProvider.class);
        when(visionProvider.getName()).thenReturn("deepseek-provider");
        when(visionProvider.chat(anyList(), isNull(), eq("deepseek-v4-flash"), any()))
                .thenThrow(new LLMException("LLM provider is closed", "LLM_PROVIDER_CLOSED"));

        ViewImageTool tool = new ViewImageTool(textOnlyGlobalWithVisionFallbackConfig(), null,
                visionRouterOf(visionProvider));
        tool.setApprovalExecutionContext(new AgentExecutionContext(
                mock(LLMProvider.class), "test", "text-main", 1, 128, 1L)
                .withModelSnapshot("text-main", false));
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("识图模型暂不可用"), "应给出可读提示: " + result);
        assertFalse(result.contains("LLM provider is closed"), "不得透出原始异常: " + result);
    }

    // ==================== 目录扫描与分批翻页 ====================

    @Test
    @DisplayName("目录批量：默认每批 8 张，并给出下一批 offset")
    void directory_defaultBatchSizeAndPagingHint() throws Exception {
        for (int i = 0; i < 12; i++) {
            writePng(tempDir.resolve(String.format("shot-%02d.png", i)), 40, 30);
        }

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("已加载 8 张图片"), "默认批次应为 8 张: " + result);
        assertTrue(result.contains("第 1-8 张，共 12 张"), "应写明批次与总数: " + result);
        assertTrue(result.contains("offset=8"), "应给出下一批 offset: " + result);
        assertEquals(8, tool.drainAttachedImages().size(), "多模态通路应回传 8 张图片");
    }

    @Test
    @DisplayName("翻页：offset=8 取到剩余 4 张并提示已到末尾")
    void directory_secondPageReachesEnd() throws Exception {
        for (int i = 0; i < 12; i++) {
            writePng(tempDir.resolve(String.format("shot-%02d.png", i)), 40, 30);
        }

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString(), "offset", 8));

        assertTrue(result.contains("已加载 4 张图片"), "第二批应为 4 张: " + result);
        assertTrue(result.contains("第 9-12 张，共 12 张"), "应写明批次与总数: " + result);
        assertTrue(result.contains("已到末尾"), "应提示已到末尾: " + result);
        assertFalse(result.contains("offset=12"), "末尾不应再给翻页 offset");
    }

    @Test
    @DisplayName("确定性顺序：按文件名升序，翻页不重不漏")
    void directory_orderingIsDeterministic() throws Exception {
        writePng(tempDir.resolve("b.png"), 10, 10);
        writePng(tempDir.resolve("a.png"), 20, 20);
        writePng(tempDir.resolve("c.png"), 30, 30);

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString()));

        int indexA = result.indexOf("a.png");
        int indexB = result.indexOf("b.png");
        int indexC = result.indexOf("c.png");
        assertTrue(indexA < indexB && indexB < indexC, "应按文件名升序: " + result);
        // 尺寸来自文件头（只读头部，不解全图）
        assertTrue(result.contains("20x20"), "应读出 a.png 的尺寸: " + result);
    }

    // ==================== 过滤与边界 ====================

    @Test
    @DisplayName("非图片文件被过滤，不进入清单")
    void directory_nonImageFilesAreFiltered() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);
        Files.writeString(tempDir.resolve("audit.json"), "{}");
        Files.writeString(tempDir.resolve("notes.txt"), "hello");

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("共 1 张"), "只应识别到 1 张图片: " + result);
        assertFalse(result.contains("audit.json"), "非图片不应出现在清单: " + result);
    }

    @Test
    @DisplayName("pattern：glob 过滤只取匹配的文件名")
    void directory_globPatternFilters() throws Exception {
        writePng(tempDir.resolve("dark-chat.png"), 10, 10);
        writePng(tempDir.resolve("light-chat.png"), 10, 10);
        writePng(tempDir.resolve("dark-agents.png"), 10, 10);

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString(), "pattern", "dark-*.png"));

        assertTrue(result.contains("共 2 张"), "glob 应只匹配 dark-*.png: " + result);
        assertTrue(result.contains("dark-chat.png"));
        assertFalse(result.contains("light-chat.png"));
    }

    @Test
    @DisplayName("recursive：默认不递归，开启后包含子目录图片")
    void directory_recursiveOptIn() throws Exception {
        writePng(tempDir.resolve("top.png"), 10, 10);
        writePng(tempDir.resolve("nested/deep.png"), 10, 10);

        ViewImageTool nonRecursive = tool(visionCapableConfig());
        assertTrue(nonRecursive.execute(Map.of("path", tempDir.toString())).contains("共 1 张"),
                "默认不应递归子目录");

        ViewImageTool recursive = tool(visionCapableConfig());
        assertTrue(recursive.execute(Map.of("path", tempDir.toString(), "recursive", true))
                        .contains("共 2 张"),
                "recursive=true 应包含子目录图片");
    }

    @Test
    @DisplayName("limit 上限被钳制到 20")
    void limit_isClampedToMaximum() throws Exception {
        for (int i = 0; i < 25; i++) {
            writePng(tempDir.resolve(String.format("shot-%02d.png", i)), 10, 10);
        }

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString(), "limit", 999));

        assertTrue(result.contains("已加载 20 张图片"), "limit 应被钳制到 20: " + result);
        assertEquals(20, tool.drainAttachedImages().size());
    }

    @Test
    @DisplayName("offset 越界：返回可读提示而不是异常")
    void offset_outOfRangeReturnsHint() throws Exception {
        writePng(tempDir.resolve("only.png"), 10, 10);

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString(), "offset", 5));

        assertTrue(result.contains("超出范围"), "应提示 offset 越界: " + result);
        assertTrue(tool.drainAttachedImages().isEmpty(), "越界不应回传图片");
    }

    @Test
    @DisplayName("目录下无图片：给出支持格式说明而非空结果")
    void directory_noImagesExplainsSupportedFormats() throws Exception {
        Files.writeString(tempDir.resolve("notes.txt"), "hello");

        String result = tool(visionCapableConfig()).execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("没有找到可查看的图片"), result);
        assertTrue(result.contains("png/jpg/jpeg/gif/webp"), "应说明支持的格式: " + result);
    }

    @Test
    @DisplayName("单文件：直接传一张图片路径也能看图")
    void singleFile_isSupported() throws Exception {
        Path image = tempDir.resolve("one.png");
        writePng(image, 12, 34);

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", image.toString()));

        assertTrue(result.contains("已加载 1 张图片"), result);
        assertEquals(List.of(image.toAbsolutePath().normalize().toString()), tool.drainAttachedImages());
    }

    @Test
    @DisplayName("路径不存在：返回错误提示")
    void missingPath_returnsError() {
        String result = tool(visionCapableConfig())
                .execute(Map.of("path", tempDir.resolve("nope").toString()));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("路径不存在"), result);
    }

    @Test
    @DisplayName("缺少 path 参数：返回错误提示")
    void missingPathArgument_returnsError() {
        String result = tool(visionCapableConfig()).execute(Map.of());
        assertTrue(result.startsWith("错误:"), result);
    }

    // ==================== 两条通路 ====================

    @Test
    @DisplayName("真·多模态：回传图片绝对路径供注入对话")
    void visionCapableMainModel_attachesImages() throws Exception {
        Path image = tempDir.resolve("shot.png");
        writePng(image, 10, 10);

        ViewImageTool tool = tool(visionCapableConfig());
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("已直接加入本次对话"), "应说明图片已进入对话: " + result);
        assertEquals(List.of(image.toAbsolutePath().normalize().toString()), tool.drainAttachedImages());
    }

    @Test
    @DisplayName("排空语义：drain 取走即清空，不会泄漏到下一次调用")
    void drainAttachedImages_clearsAfterRead() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        ViewImageTool tool = tool(visionCapableConfig());
        tool.execute(Map.of("path", tempDir.toString()));

        assertEquals(1, tool.drainAttachedImages().size());
        assertTrue(tool.drainAttachedImages().isEmpty(), "第二次 drain 必须为空");
    }

    @Test
    @DisplayName("自动降级：主模型纯文本且未知识图模型时，给出可操作提示")
    void textOnlyMainModelWithoutVisionModel_returnsActionableHint() throws Exception {
        writePng(tempDir.resolve("shot.png"), 10, 10);

        ViewImageTool tool = tool(textOnlyConfig());
        String result = tool.execute(Map.of("path", tempDir.toString()));

        assertTrue(result.contains("未标记为支持多模态"), result);
        assertTrue(result.contains("supports_vision"), "应给出标记多模态的解决方式: " + result);
        assertTrue(result.contains("识图模型"), "应给出配置识图模型的解决方式: " + result);
        assertFalse(result.contains("已加载 1 张图片"), "降级失败不应宣称已加载图片");
        assertTrue(tool.drainAttachedImages().isEmpty(), "纯文本主模型不应回传图片附件");
    }

    // ==================== 工具元信息 ====================

    @Test
    @DisplayName("工具元信息：名称、必填参数与描述关键词")
    void metadata_isWellFormed() {
        ViewImageTool tool = tool(visionCapableConfig());

        assertEquals("view_image", tool.name());
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) tool.parameters().get("required");
        assertTrue(required.contains("path"), "path 应为必填参数");
        assertTrue(tool.description().contains("目录"), "描述应说明支持目录批量");
    }
}
