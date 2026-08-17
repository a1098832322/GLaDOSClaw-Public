package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * 视觉识别工具（Vision Tool）。
 * <p>
 * 允许 AI 主动调用识图模型分析图片内容。
 * AI 在需要识别/描述图片时调用此工具，而不依赖硬编码的预处理逻辑。
 * <p>
 * 工作方式：
 * <ol>
 *   <li>AI 调用 vision_analyze，传图片路径</li>
 *   <li>工具用已配置的识图模型（agent.visionModel）发起请求</li>
 *   <li>返回文字描述给 AI</li>
 * </ol>
 */
public class VisionTool implements Tool {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    private final Config config;
    private final LLMProvider mainProvider;
    private LLMProvider visionProvider;

    public VisionTool(Config config, LLMProvider mainProvider) {
        this.config = config;
        this.mainProvider = mainProvider;
    }

    /** 注入独立的识图模型 Provider（如果和主 Provider 不同） */
    public void setVisionProvider(LLMProvider visionProvider) {
        this.visionProvider = visionProvider;
    }

    @Override
    public String name() {
        return "vision_analyze";
    }

    @Override
    public String description() {
        return "使用识图模型分析图片内容。当你需要识别、描述或分析任何图片时调用此工具。" +
               "参数 image_path 为图片的本地绝对路径（如 C:/Users/xxx/screenshot.png 或 workspace/uploads/xxx.png）。";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "image_path", Map.of(
                    "type", "string",
                    "description", "图片的本地文件路径（绝对路径或相对于 workspace 的路径）"
                ),
                "question", Map.of(
                    "type", "string",
                    "description", "关于该图片的具体问题（可选，如'这张图里有什么错误'）"
                )
            ),
            "required", List.of("image_path")
        );
    }

    @Override
    public String execute(Map<String, Object> args) {
        String imagePath = (String) args.get("image_path");
        String question = (String) args.getOrDefault("question", "");

        if (imagePath == null || imagePath.isBlank()) {
            return "错误: 请提供图片路径 (image_path)";
        }

        // 解析路径
        Path path = Paths.get(imagePath);
        if (!path.isAbsolute()) {
            String workspace = config.getWorkspacePath();
            path = Paths.get(workspace, imagePath);
        }

        if (!Files.exists(path)) {
            return "错误: 图片文件不存在 — " + path.toAbsolutePath();
        }

        String visionModel = config.getAgent().getVisionModel();
        if (visionModel == null || visionModel.isBlank()) {
            return "未配置识图模型。请在 提供商配置 → 识图模型 中设置一个多模态模型。";
        }

        try {
            // 优先使用独立的识图 Provider，否则回退到主 Provider
            LLMProvider provider = visionProvider != null ? visionProvider : mainProvider;
            if (provider == null) {
                return "错误: LLM Provider 未就绪";
            }

            String prompt = question != null && !question.isBlank()
                    ? "请详细分析这张图片并回答以下问题：" + question
                    : "请详细描述这张图片的内容。";

            List<Message> msgs = List.of(Message.user(prompt, List.of(path.toAbsolutePath().toString())));

            LLMResponse response = provider.chat(msgs, null, visionModel, Map.of());
            if (response != null && response.getContent() != null) {
                logger.info("Vision tool analyzed image", Map.of(
                        "model", visionModel,
                        "path", path.toString(),
                        "resultLen", String.valueOf(response.getContent().length())
                ));
                return response.getContent();
            }
            return "识图模型返回了空响应。";
        } catch (Exception e) {
            logger.error("Vision tool failed", Map.of(
                    "path", imagePath,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            ));
            return "识图调用失败: " + (e.getMessage() != null ? e.getMessage() : "未知错误");
        }
    }
}
