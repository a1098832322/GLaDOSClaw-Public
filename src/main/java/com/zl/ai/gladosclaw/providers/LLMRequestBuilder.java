package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * LLM 请求体构建器。
 * 
 * 负责将消息、工具定义和选项转换为 OpenAI 兼容的 JSON 格式，
 * 支持多模态内容（文本+图片）和不同 LLM 提供商的差异处理。
 */
public class LLMRequestBuilder {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("provider");
    private final ObjectMapper objectMapper;
    
    public LLMRequestBuilder() {
        this.objectMapper = new ObjectMapper();
    }
    
    public LLMRequestBuilder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }
    
    /**
     * 构建 HTTP 请求体。
     * 
     * 将消息、工具定义和选项转换为 OpenAI 兼容的 JSON 格式。
     * 
     * @param messages 对话消息列表
     * @param tools 工具定义列表
     * @param model 模型名称
     * @param options 额外选项（如 max_tokens、temperature）
     * @return JSON 请求体对象
     * @throws Exception 构建失败时抛出异常
     */
    public ObjectNode buildRequestBody(List<Message> messages, List<ToolDefinition> tools, 
                                       String model, Map<String, Object> options) throws Exception {
        ObjectNode requestBody = objectMapper.createObjectNode();
        requestBody.put("model", model);
        
        // 添加消息
        ArrayNode messagesArray = requestBody.putArray("messages");
        // 修复整段历史，调用与对应 tool 结果必须一起处理，不能只过滤声明。
        for (Message msg : normalizeSystemFirst(com.zl.ai.gladosclaw.agent.ToolCallPairing.repair(messages))) {
            messagesArray.add(buildMessageNode(msg));
        }
        
        // 添加工具定义
        if (tools != null && !tools.isEmpty()) {
            ArrayNode toolsArray = requestBody.putArray("tools");
            for (ToolDefinition tool : tools) {
                toolsArray.add(buildToolNode(tool));
            }
            requestBody.put("tool_choice", "auto");
        }
        
        // 添加选项参数
        addOptions(requestBody, model, options);
        RequestParameterFilter.apply(requestBody, options);

        return requestBody;
    }
    
    /**
     * 将请求体对象序列化为 JSON 字符串。
     *
     * @param requestBody 请求体对象
     * @return JSON 字符串
     * @throws JsonProcessingException 序列化失败时抛出异常
     */
    public String toJson(ObjectNode requestBody) throws JsonProcessingException {
        return objectMapper.writeValueAsString(requestBody);
    }

    /**
     * 保证 system 消息只出现在消息列表开头（防御性兜底）。
     *
     * <p>OpenAI 兼容 API 要求 system 必须位于消息列表最前，否则返回
     * "System message must be at the beginning"。个别路径（如空响应恢复提示）
     * 曾把 system 追加到已有 user/assistant/tool 消息之后，这里在序列化前统一
     * 把非开头的 system 提前到开头 system 块之后，防止任一上游路径触发该错误。</p>
     */
    private List<Message> normalizeSystemFirst(List<Message> messages) {
        if (messages == null || messages.isEmpty()) return messages;
        int firstNonSystem = 0;
        while (firstNonSystem < messages.size()
                && "system".equals(messages.get(firstNonSystem).getRole())) {
            firstNonSystem++;
        }
        boolean hasLateSystem = false;
        for (int i = firstNonSystem; i < messages.size(); i++) {
            if ("system".equals(messages.get(i).getRole())) {
                hasLateSystem = true;
                break;
            }
        }
        if (!hasLateSystem) return messages;
        logger.warn("Normalized misplaced system message(s) to the beginning of the request", Map.of(
                "total_messages", messages.size(),
                "leading_system", firstNonSystem));
        java.util.List<Message> normalized = new java.util.ArrayList<>();
        for (Message m : messages) {
            if ("system".equals(m.getRole())) normalized.add(m);
        }
        for (Message m : messages) {
            if (!"system".equals(m.getRole())) normalized.add(m);
        }
        return normalized;
    }

    /**
     * 构建单个消息节点，支持多模态内容（文本+图片）。
     * 
     * 当消息包含图片时，使用 OpenAI Vision API 格式：
     * content 字段为数组，包含 text 和 image_url 类型的元素。
     * 
     * @param msg 消息对象
     * @return JSON 消息节点
     * @throws Exception 构建失败时抛出异常
     */
    ObjectNode buildMessageNode(Message msg) throws Exception {
        ObjectNode msgNode = objectMapper.createObjectNode();
        msgNode.put("role", msg.getRole());
        
        // 检查是否包含图片（多模态消息）
        if (msg.hasImages() && "user".equals(msg.getRole())) {
            // 多模态格式：content 为数组
            ArrayNode contentArray = msgNode.putArray("content");
            
            // 非图片附件引用缓冲区；文档实际读取交给模型的 skill/tool。
            StringBuilder textContent = new StringBuilder();

            // 添加图片和文档内容
            for (String filePath : msg.getImages()) {
                // 判断是 Base64 数据还是文件路径
                if (filePath.startsWith("data:")) {
                    // 已经是 Base64 格式
                    if (isImageMimeType(filePath)) {
                        // 图片：添加到视觉内容
                        addImageToContent(contentArray, filePath);
                    } else {
                        // 非图片 data URI：保留附件引用，不在 Java 侧解析。
                        appendAttachmentReference(textContent, filePath, "uploaded-document");
                    }
                } else {
                    // 文件路径
                    if (isImageFile(filePath)) {
                        // 图片：读取并添加
                        String imageUrl = readImageAsBase64(filePath);
                        if (imageUrl == null) {
                            // 历史消息可能引用已被清理或改名的图片（如渲染产物重跑后帧号变化）。
                            // 这类失效引用不能阻断整轮请求，否则该会话永久无法继续；降级为文本占位，
                            // 让模型知道图片原本存在但已不可用，从而用文字继续推进对话。
                            appendUnavailableImageReference(textContent, filePath);
                        } else {
                            addImageToContent(contentArray, imageUrl);
                        }
                    } else {
                        // 非图片附件：传递明确路径，交给模型的 skill/tool 读取。
                        appendAttachmentReference(textContent, filePath,
                                Paths.get(filePath).getFileName().toString());
                    }
                }
            }
            
            // 文本与附件说明合并成一个 text 节点，且只发一次。
            // 此前文本先作为独立节点加入、随后又拼进 fullContent 再发一次，导致用户输入重复。
            String textPart = msg.getContent() != null ? msg.getContent() : "";
            if (!textContent.isEmpty()) {
                textPart = textPart.isEmpty() ? textContent.toString() : textPart + "\n\n" + textContent;
            }
            if (!textPart.isBlank()) {
                ObjectNode textNode = objectMapper.createObjectNode();
                textNode.put("type", "text");
                textNode.put("text", textPart.trim());
                // 插到首位，保持“先文字后图片”的阅读顺序
                contentArray.insert(0, textNode);
            }
        } else {
            // 纯文本格式
            if (msg.getContent() != null) {
                msgNode.put("content", msg.getContent());
            }
        }
        
        if (msg.getToolCallId() != null) {
            msgNode.put("tool_call_id", msg.getToolCallId());
        }
        
        if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
            ArrayNode toolCallsArray = msgNode.putArray("tool_calls");
            for (ToolCall tc : msg.getToolCalls()) {
                ObjectNode tcNode = toolCallsArray.addObject();
                tcNode.put("id", tc.getId());
                tcNode.put("type", tc.getType() != null ? tc.getType() : "function");
                ObjectNode funcNode = tcNode.putObject("function");
                funcNode.put("name", tc.getName());
                if (tc.getArguments() != null) {
                    funcNode.put("arguments", objectMapper.writeValueAsString(tc.getArguments()));
                }
            }
        }
        
        return msgNode;
    }
    
    /**
     * 读取图片文件并转换为 Base64 格式。
     * 
     * @param imagePath 图片文件路径
     * @return Base64 编码的图片数据（包含 data URI 前缀），读取失败返回 null
     */
    private String readImageAsBase64(String imagePath) {
        try {
            Path path = Paths.get(imagePath);
            
            // 检查文件是否存在
            if (!Files.exists(path)) {
                logger.error("Image file not found", Map.of(
                        "path", imagePath,
                        "absolute_path", path.toAbsolutePath().toString()));
                return null;
            }
            
            byte[] imageBytes = Files.readAllBytes(path);
            String base64 = Base64.getEncoder().encodeToString(imageBytes);
            
            // 根据文件扩展名确定 MIME 类型
            String mimeType = getMimeType(imagePath);
            String result = "data:" + mimeType + ";base64," + base64;
            
            logger.info("图片读取成功", Map.of(
                    "path", imagePath,
                    "size_bytes", imageBytes.length,
                    "base64_length", result.length()));
            
            return result;
        } catch (Exception e) {
            logger.error("Failed to read image", Map.of(
                    "path", imagePath,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            return null;
        }
    }
    
    /**
     * 根据文件路径获取 MIME 类型。
     */
    private String getMimeType(String path) {
        String lower = path.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";  // 默认二进制流
    }

    /**
     * 判断文件路径是否为图片文件。
     */
    private boolean isImageFile(String path) {
        String lower = path.toLowerCase();
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") 
            || lower.endsWith(".gif") || lower.endsWith(".webp");
    }
    
    /**
     * 添加图片到内容数组
     */
    private void addImageToContent(ArrayNode contentArray, String imageUrl) {
        ObjectNode imageNode = contentArray.addObject();
        imageNode.put("type", "image_url");
        ObjectNode imageUrlNode = imageNode.putObject("image_url");
        imageUrlNode.put("url", imageUrl);
    }
    
    /** 将附件的明确路径和文件名交给模型，由模型按已安装技能决定如何读取。 */
    private void appendAttachmentReference(StringBuilder textContent, String path, String fileName) {
        if (textContent.length() > 0) {
            textContent.append("\n\n");
        }
        textContent.append("[附件]\n")
                .append("文件名: ").append(fileName).append('\n')
                .append("存储路径: ").append(path).append('\n')
                .append("请根据文件类型调用合适的技能或工具读取该文件。\n");
    }

    /**
     * 为已失效的图片附件写入说明文本。
     *
     * <p>历史消息里的图片可能是临时产物，重跑生成任务后被清理或改名。此处只标注
     * “已失效”并保留原路径，不提示模型去读取，避免它在不存在的文件上做无效工具调用。</p>
     */
    private void appendUnavailableImageReference(StringBuilder textContent, String path) {
        if (textContent.length() > 0) {
            textContent.append("\n\n");
        }
        textContent.append("[图片附件已失效]\n")
                .append("原路径: ").append(path).append('\n')
                .append("该图片已不在磁盘上（可能已被清理或重新生成），本轮无法查看其内容，")
                .append("请基于文字信息继续处理，如需画面细节请让用户重新上传。\n");
    }
    
    /**
     * 判断 data URI 是否为图片类型。
     */
    private boolean isImageMimeType(String dataUri) {
        if (!dataUri.startsWith("data:")) {
            return false;
        }
        int commaIndex = dataUri.indexOf(',');
        if (commaIndex == -1) {
            return false;
        }
        String header = dataUri.substring(5, commaIndex);
        String mimeType = header.split(";")[0];
        return mimeType.startsWith("image/");
    }
    
    /**
     * 构建工具定义节点。
     * 
     * @param tool 工具定义对象
     * @return JSON 工具节点
     */
    private ObjectNode buildToolNode(ToolDefinition tool) {
        ObjectNode toolNode = objectMapper.createObjectNode();
        toolNode.put("type", tool.getType());
        ObjectNode funcNode = toolNode.putObject("function");
        funcNode.put("name", tool.getFunction().getName());
        funcNode.put("description", tool.getFunction().getDescription());
        funcNode.set("parameters", objectMapper.valueToTree(tool.getFunction().getParameters()));
        return toolNode;
    }
    
    /**
     * 添加请求选项参数。
     * 
     * 根据不同模型自动适配参数名称（如 max_tokens vs max_completion_tokens）。
     * 
     * @param requestBody 请求体对象
     * @param model 模型名称
     * @param options 选项映射
     */
    private void addOptions(ObjectNode requestBody, String model, Map<String, Object> options) {
        options = RequestParameterFilter.options(options);
        RequestParameterFilter.apply(requestBody, options);
        if (options == null) return;
        if (options.get("prompt_cache_key") instanceof String cacheKey && !cacheKey.isBlank()) {
            requestBody.put("prompt_cache_key", cacheKey);
        }

        if (options.containsKey("max_tokens")) {
            // 处理不同模型的 max_tokens 参数名称
            String lowerModel = model.toLowerCase();
            String paramName = (lowerModel.contains("glm") || lowerModel.contains("o1"))
                    ? "max_completion_tokens"
                    : "max_tokens";
            requestBody.put(paramName, ((Number) options.get("max_tokens")).intValue());
        }

        if (options.containsKey("stream")) {
            requestBody.put("stream", Boolean.TRUE.equals(options.get("stream")));
        }
        if (options.get("parallel_tool_calls") instanceof Boolean parallel) {
            requestBody.put("parallel_tool_calls", parallel);
        }

        if (options.containsKey("temperature")) {
            requestBody.put("temperature", ((Number) options.get("temperature")).doubleValue());
        }

        // OpenAI 推理模型的标准控制参数。推理摘要是否返回由上游模型/网关决定；
        // 若返回，StreamResponseParser 会将其映射为既有的 THINKING 事件。
        if (options.containsKey("reasoning_effort")) {
            requestBody.put("reasoning_effort", String.valueOf(options.get("reasoning_effort")));
        }

        // 启用/显式关闭模型思考
        // DashScope 格式：enable_thinking: true / false
        // 必须无条件写入：此前只在 TRUE 时写入，会把显式关闭（false）静默吞掉，
        // 使用户以为已关闭而实际仍走模型默认。
        if (options.containsKey("enable_thinking")) {
            requestBody.put("enable_thinking", Boolean.TRUE.equals(options.get("enable_thinking")));
        }
        // DeepSeek 格式：thinking: {type: "enabled" | "disabled"}
        if (options.containsKey("thinking")) {
            Object thinkingValue = options.get("thinking");
            if (thinkingValue instanceof Map) {
                ObjectNode thinkingNode = objectMapper.createObjectNode();
                @SuppressWarnings("unchecked")
                Map<String, Object> thinkingMap = (Map<String, Object>) thinkingValue;
                for (Map.Entry<String, Object> entry : thinkingMap.entrySet()) {
                    thinkingNode.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
                requestBody.set("thinking", thinkingNode);
            }
        }
    }
}
