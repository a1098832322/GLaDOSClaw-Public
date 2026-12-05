package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.io.IOException;

/**
 * 生图协议适配器（需求 §4.2）：把「与某家 API 怎么说话」这件事整体隔离在一个实现里。
 *
 * <p>职责边界：</p>
 * <ul>
 *   <li><b>prepare</b>：把与厂商无关的 {@link ImageGenerationRequest} 编译成一次
 *       可直接发送的请求（URL/method/header/body），<b>不发网络请求</b>——
 *       这是分级自检「静态干跑零外网」的地基；</li>
 *   <li><b>submit</b>：发送并返回 {@link ProviderSubmission}：要么直接拿到结果
 *       （同步协议），要么拿到任务引用（异步协议）；</li>
 *   <li><b>poll</b>：异步协议的单次轮询；同步协议不实现（返回 RUNNING 之外无意义）；</li>
 *   <li><b>mapError</b>：把 HTTP 状态 + 响应体映射为可读、可判定的错误。</li>
 * </ul>
 *
 * <p>硬性约定：适配器<b>不做</b>参数的业务校验（那是能力 Schema 与
 * {@code ImageRequestValidator} 的职责）、<b>不做</b>模型回退、<b>不猜</b>成本。</p>
 */
public interface ImageProtocolAdapter {

    /** 本适配器负责的协议。 */
    ImageGenerationProtocol protocolId();

    /** 协议能力声明（决定调用方能否期望结果直出、能否轮询/取消）。 */
    AdapterCapabilities capabilities();

    /**
     * 编译一次请求而不发送网络请求。
     *
     * <p>注意：读取参考图字节（URL 形态需要下载）属于「准备」的一部分，因此
     * 静态干跑请使用 {@link PreparedImageRequest#redactedPreview()} 而不是直接
     * 比对 body。</p>
     */
    PreparedImageRequest prepare(ImageGenerationRequest request,
                                 ModelsConfig.ModelDefinition definition,
                                 ProvidersConfig.ProviderConfig provider) throws IOException;

    /**
     * 发送已编译的请求。
     *
     * <p>{@code request} 一并传入是为了日志与「多步提交」协议（如 ComfyUI 需先上传
     * 参考图再提交工作流）能拿到与 prepare 相同的输入——适配器不得据此重新解释
     * 参数，参数合法性仍由 Schema/Validator 负责。</p>
     */
    ProviderSubmission submit(PreparedImageRequest prepared,
                              ImageGenerationRequest request,
                              ModelsConfig.ModelDefinition definition,
                              ProvidersConfig.ProviderConfig provider,
                              CancellationToken token) throws IOException;

    /**
     * 异步协议的单次轮询；同步协议默认返回 {@link ProviderTaskStatus#running()}。
     *
     * @param ref {@link ProviderSubmission#ref()} 返回的任务引用
     */
    default ProviderTaskStatus poll(ProviderTaskRef ref,
                                    ModelsConfig.ModelDefinition definition,
                                    ProvidersConfig.ProviderConfig provider,
                                    CancellationToken token) throws IOException {
        return ProviderTaskStatus.running();
    }

    /**
     * 一次<b>只读、不产出</b>的连通性探测请求（分级自检第二档）。
     *
     * <p>返回 {@code null} 表示本协议没有安全的免费探测路径：调用方必须如实告知
     * 用户「本协议只能做最小真实生成」，<b>不得</b>退化成一次可能计费的调用。</p>
     *
     * <p>约定：探测请求不得创建任何供应商侧资源、不得携带图片字节；鉴权头可以带
     * （这正是「凭证是否有效」的探测手段），因此云端协议必须先取得用户确认。</p>
     */
    default PreparedImageRequest probeRequest(ModelsConfig.ModelDefinition definition,
                                              ProvidersConfig.ProviderConfig provider) {
        return null;
    }

    /**
     * HTTP 失败的标准映射：默认「生图 HTTP {status}: {脱敏摘录}」（与历史消息一致）。
     * 有结构化错误码的协议（如百炼）在自己的适配器内覆写。
     */
    default ProviderError mapError(int httpStatus, String body, Throwable cause) {
        return new ProviderError(String.valueOf(httpStatus),
                "生图 HTTP " + httpStatus + ": " + AdapterSupport.preview(body), false);
    }

    /** 轮询超时时的用户可读错误（各协议文案沿用历史实现）。 */
    default String timeoutMessage() {
        return "生图任务超时（" + AdapterSupport.ASYNC_TIMEOUT_SECONDS + "s）";
    }
}
