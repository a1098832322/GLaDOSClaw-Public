package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 同步图片响应解析器（需求 §9.1 协议分层）。
 *
 * <p>只解析<b>标准同步图片 JSON</b>（OpenAI Images 形态：{@code data[].b64_json}
 * 或 {@code data[].url}），URL 的实际下载与校验由调用方注入的下载器完成——
 * 下载必须走受控 GET（SSRF/host 白名单/魔数/大小限制），见 §9.3。</p>
 *
 * <p>本类与聊天流解析（{@code StreamResponseParser}）严格无关：聊天 SSE 中的
 * 进度文本、完成文案或 Markdown 图片 URL 永远不会进入这里；反之这里也不解析
 * 任何普通文本。</p>
 */
public final class ImageSyncResponseParser {

    private ImageSyncResponseParser() {
    }

    /** 受控图片下载 seam（生产绑定 AdapterSupport 的安全下载实现）。 */
    @FunctionalInterface
    public interface UrlImageDownloader {
        ImageGenerationResult.ImageOutput download(String url) throws IOException;
    }

    /**
     * 解析同步图片 JSON 响应。
     *
     * @throws IOException JSON 非法、没有 data 数组、单项目缺少 b64_json/url，
     *                     或整批响应不含任何图片（错误消息只含脱敏摘录）
     */
    public static List<ImageGenerationResult.ImageOutput> parse(String responseBody,
                                                                UrlImageDownloader downloader)
            throws IOException {
        JsonNode node;
        try {
            node = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(responseBody);
        } catch (IOException e) {
            throw new IOException("生图响应不是合法 JSON: " + preview(responseBody));
        }
        JsonNode data = node.path("data");
        if (!data.isArray() || data.isEmpty()) {
            throw new IOException(asyncHint(node, responseBody));
        }
        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        for (JsonNode item : data) {
            String b64 = item.path("b64_json").asText(null);
            if (b64 != null && !b64.isBlank()) {
                images.add(new ImageGenerationResult.ImageOutput(
                        item.path("mime_type").asText("image/png"), b64));
                continue;
            }
            String url = item.path("url").asText(null);
            if (url != null && !url.isBlank()) {
                // 受控 GET + 校验由下载器负责；仅收到外链文本不构成成功（需求 §4.2）
                images.add(downloader.download(url));
                continue;
            }
            throw new IOException("生图响应项缺少 b64_json/url 字段: " + preview(responseBody));
        }
        if (images.isEmpty()) {
            throw new IOException("生图响应中未包含图片: " + preview(responseBody));
        }
        return images;
    }

    /** 脱敏摘录：只取前 200 字符并压掉换行，供错误消息携带。 */
    private static String preview(String text) {
        if (text == null) return "";
        String single = text.replace("\n", " ").replace("\r", " ").trim();
        return single.length() <= 200 ? single : single.substring(0, 200) + "…";
    }

    /**
     * 识别「异步任务受理」响应：供应商没在 60 秒内出图时，会把请求转成后台任务并
     * 返回 {@code task_id}（RightCode / OpenAI 兼容中转站的常见行为）。
     *
     * <p>同步解析链路拿到这种响应时绝不能只说「未包含图片」——那会让人误以为是
     * 参考图或提示词问题，实际是模型没开异步执行模式。这里给出可执行的指引。</p>
     */
    private static String asyncHint(JsonNode node, String responseBody) {
        String taskId = node.path("task_id").asText(null);
        if (taskId == null || taskId.isBlank()) {
            taskId = node.path("id").asText(null);
            // id 只在与 status 同时出现时才当作任务号，避免把普通响应误判为异步
            String status = node.path("status").asText("");
            if (taskId == null || taskId.isBlank()
                    || !(status.equalsIgnoreCase("processing")
                    || status.equalsIgnoreCase("queued")
                    || status.equalsIgnoreCase("pending"))) {
                return "生图响应中未包含图片: " + preview(responseBody);
            }
        }
        return "该接口返回的是异步任务（task_id=" + taskId + "），当前模型未启用异步执行模式，"
                + "同步链路无法取回结果。请在模型配置中启用 image_execution（mode=async）"
                + "并配置轮询参数: " + preview(responseBody);
    }
}
