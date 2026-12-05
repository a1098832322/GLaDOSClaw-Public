package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.adapter.AdapterSupport;
import com.zl.ai.gladosclaw.providers.adapter.GoogleGenerateContentAdapter;
import com.zl.ai.gladosclaw.providers.adapter.ImageProtocolAdapter;
import com.zl.ai.gladosclaw.providers.adapter.ImageProtocolAdapters;
import com.zl.ai.gladosclaw.providers.adapter.PreparedImageRequest;
import com.zl.ai.gladosclaw.providers.adapter.ProviderSubmission;
import com.zl.ai.gladosclaw.providers.adapter.ProviderTaskRef;
import com.zl.ai.gladosclaw.providers.adapter.ProviderTaskStatus;
import com.zl.ai.gladosclaw.providers.adapter.QwenImageProtocol;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.io.IOException;
import java.util.List;

/**
 * 生图协议驱动器（通用生图架构 Phase 2 §4.2）。
 *
 * <p>Phase 2 起，本类<b>不再</b>包含任何按厂商分叉的请求构造/解析代码——那些全部
 * 下沉到 {@code providers.adapter} 包，每个协议一个适配器。这里只保留三层结构里
 * 「最外层」的那件事：把一次调用串成 <b>prepare → submit →（异步则）poll</b>，
 * 并统一掌握异步轮询节奏（2s 间隔 / 300s 上限）。</p>
 *
 * <p>仍然留在这里的静态方法分两类：</p>
 * <ol>
 *   <li>对外的兼容门面（{@link #buildQwenImageBody}、{@link #parseQwenImageResponse}、
 *       {@link #buildAsyncSubmitBody}）——声明式异步任务引擎与既有测试依赖它们，
 *       实现已委托给适配器层，行为逐字段不变；</li>
 *   <li>{@link #generate} 本身。</li>
 * </ol>
 *
 * <p>端点约定（与 Phase 0 差异矩阵一致）：一律相对 {@code provider.apiBase} 拼接。</p>
 */
public final class ImageRequestBuilder {

    /** 单张参考图上限（与 view_image 的单图上限一致），防止请求体失控。 */
    public static final long MAX_IMAGE_BYTES = AdapterSupport.MAX_IMAGE_BYTES;

    private ImageRequestBuilder() {}

    /** 按协议执行一次生图请求。 */
    public static ImageGenerationResult generate(ImageGenerationRequest request,
                                                 ModelsConfig.ModelDefinition definition,
                                                 ProvidersConfig.ProviderConfig provider) throws IOException {
        return generate(request, definition, provider, new CancellationToken());
    }

    /**
     * 按协议执行一次生图请求。
     *
     * @throws IOException 网络/协议错误；调用方（ImageGenerationService）负责换下一个候选模型
     */
    public static ImageGenerationResult generate(ImageGenerationRequest request,
                                                 ModelsConfig.ModelDefinition definition,
                                                 ProvidersConfig.ProviderConfig provider,
                                                 CancellationToken token) throws IOException {
        ImageGenerationProtocol protocol = definition.getSafeImageProtocol();
        if (protocol == ImageGenerationProtocol.NONE) {
            throw new IOException("模型 " + definition.getModel()
                    + " 未配置生图协议（image_protocol），无法发起生图请求");
        }
        ImageProtocolAdapter adapter = ImageProtocolAdapters.forProtocol(protocol);
        PreparedImageRequest prepared = adapter.prepare(request, definition, provider);
        ProviderSubmission submission = adapter.submit(prepared, request, definition, provider, token);
        if (submission.kind() == ProviderSubmission.Kind.COMPLETED) {
            return submission.result();
        }
        return awaitTask(adapter, submission.ref(), definition, provider, token);
    }

    /**
     * 异步协议的轮询循环：2s 间隔、300s 上限；超时文案由各适配器给出。
     *
     * <p>Phase 3 起，轮询阶段的失败抛<b>带状态</b>的 {@link ImageTaskException}
     * 而不是裸 {@code IOException}：任务已经创建在供应商侧，此刻的「失败」分两种，
     * 上层必须能分辨——</p>
     * <ul>
     *   <li>{@code TASK_FAILED}：上游明确说任务失败，结论确定；</li>
     *   <li>{@code POLL_FAILED} / {@code TIMEOUT}：拉不到状态，<b>结果不可判定</b>，
     *       上游可能已出图并计费，禁止自动换模型重提（需求 §8.2）。</li>
     * </ul>
     */
    private static ImageGenerationResult awaitTask(ImageProtocolAdapter adapter,
                                                   ProviderTaskRef ref,
                                                   ModelsConfig.ModelDefinition definition,
                                                   ProvidersConfig.ProviderConfig provider,
                                                   CancellationToken token) throws IOException {
        long deadline = System.currentTimeMillis() + AdapterSupport.ASYNC_TIMEOUT_SECONDS * 1000;
        while (System.currentTimeMillis() < deadline) {
            AdapterSupport.sleepQuietly(AdapterSupport.ASYNC_POLL_INTERVAL_MS);
            ProviderTaskStatus status = adapter.poll(ref, definition, provider, token);
            switch (status.state()) {
                case SUCCEEDED -> {
                    return new ImageGenerationResult(status.images(), definition.getModel(), null);
                }
                case FAILED -> throw new ImageTaskException(ImageTaskState.TASK_FAILED,
                        ImageTaskException.Phase.TASK, status.message());
                case UNKNOWN -> throw new ImageTaskException(ImageTaskState.POLL_FAILED,
                        ImageTaskException.Phase.POLL, status.message());
                case RUNNING -> { }
            }
        }
        throw new ImageTaskException(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                adapter.timeoutMessage());
    }

    // ==================== 声明式异步引擎的门面 ====================

    /**
     * 构建 OpenAI Images 文生图（T2I）JSON 请求体：model/prompt/n/size。
     *
     * <p>同步协议执行与声明式异步任务引擎（imagetask 包）共用这一份基础体；
     * 异步引擎在其上按模型配置注入 {@code async: true} 等固定字段。</p>
     */
    public static ObjectNode buildOpenAiImagesJsonBody(ImageGenerationRequest request,
                                                       ModelsConfig.ModelDefinition definition) {
        return AdapterSupport.openAiImagesJsonBody(request, definition);
    }

    /**
     * 异步任务引擎的「基础提交体」：按协议返回正确的 JSON 体。
     *
     * <p>{@code openai_images} 沿用 {@link #buildOpenAiImagesJsonBody}，图生图时补
     * {@code image} 数组（base64 data URL）——异步提交体只有 JSON 形态，RightCode 等
     * 同时支持 multipart 与 JSON 传图的中转站据此也能走异步；{@code dashscope_mm}
     * 用 {@link #buildQwenImageBody}（新版多模态 {@code input.messages} 结构）。其余协议
     * 首期不进入声明式异步引擎。</p>
     */
    public static ObjectNode buildAsyncSubmitBody(ImageGenerationRequest request,
                                                  ModelsConfig.ModelDefinition definition) throws IOException {
        if (definition.getSafeImageProtocol() == ImageGenerationProtocol.DASHSCOPE_MM) {
            return buildQwenImageBody(request, definition);
        }
        if (definition.getSafeImageProtocol() == ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT) {
            // Gemini 中转站（RightCode 的 nano-banana 系列）把文生图与参考图编辑都放在
            // 同一个 generateContent 端点，参考图以 inline_data 跟随文本
            return GoogleGenerateContentAdapter.buildBody(request);
        }
        ObjectNode body = buildOpenAiImagesJsonBody(request, definition);
        if (request.isImageToImage()) {
            AdapterSupport.addReferenceImages(body, request);
        }
        return body;
    }

    /** 构造新版多模态请求体（QWI-05）：model + input.messages[].content[] + parameters。 */
    static ObjectNode buildQwenImageBody(ImageGenerationRequest request,
                                         ModelsConfig.ModelDefinition definition) throws IOException {
        return QwenImageProtocol.buildBody(request, definition);
    }

    /** 解析新版多模态响应（QWI-06）：output.choices[].message.content[] 中 type=image 项。 */
    static List<ImageGenerationResult.ImageOutput> parseQwenImageResponse(JsonNode node, String model)
            throws IOException {
        return QwenImageProtocol.parseResponse(node);
    }
}
