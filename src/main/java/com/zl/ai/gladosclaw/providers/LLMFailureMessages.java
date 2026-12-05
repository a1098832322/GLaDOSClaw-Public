package com.zl.ai.gladosclaw.providers;

import java.util.Locale;

/**
 * 把 {@link LLMException} 的 errorCode 翻译成面向用户的提示。
 *
 * <p>模型连通性检测（{@code ModelProbeService}）与聊天流失败（{@code ChatHandler}）
 * 走的是同一套 errorCode，此前两处各自维护文案：探活能给出“无法连接到提供商，请检查
 * API 地址和网络”，而聊天只把异常 message 原样透出（如
 * “AI 流式处理失败：LLM request failed: NoRouteToHostException”）。这里统一映射，
 * 避免同类故障在界面上说法不一致。</p>
 */
public final class LLMFailureMessages {

    private LLMFailureMessages() {
    }

    /**
     * 按 errorCode 返回用户可读的失败原因，未知错误码返回 {@code null} 由调用方兜底。
     */
    public static String friendlyMessage(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) return null;
        switch (errorCode) {
            case "LLM_TIMEOUT":
                return "请求超时，请检查网络或上游服务状态";
            case "LLM_DNS":
            case "LLM_NETWORK":
            case "LLM_TLS":
                return "无法连接到提供商，请检查 API 地址和网络";
            case "LLM_CANCELLED":
                return "本次生成已取消";
            case "LLM_ROUTE_EXHAUSTED":
                return "自动路由已尝试全部候选模型，均未能连接成功，请检查网络或稍后重试";
            case "LLM_RESPONSE_PARSE":
                return "提供商返回了无法解析的响应";
            case "LLM_INVALID_TOOL_CALLS":
                return "模型返回的工具调用不完整，本轮未执行这批工具，请重试或切换模型";
            case "LLM_UPSTREAM_ERROR":
                // 上游在流里明确报了错（限流、上下文超限、参数不合法等）。
                // 与"无法解析的响应"区分开：数据是解析得了的，是上游拒绝了这次请求。
                return "提供商在处理中返回了错误，请重试或检查模型与参数";
            case "LLM_STREAM_INCOMPLETE":
                return "生成未完成：提供商提前结束了响应，请重试";
            case "LLM_STREAM_INTERRUPTED":
                return "生成被中断：连接中断，请重试";
            case "LLM_EMPTY_RESPONSE":
                return "模型返回了空响应";
            case "LLM_HTTP_401":
                return "提供商鉴权失败，请检查 API 密钥";
            case "LLM_HTTP_403":
                return "提供商鉴权失败，请检查 API 密钥、权限及模型开通状态";
            case "LLM_HTTP_404":
                return "模型或 API 接口不存在，请检查模型 ID 和地址";
            case "LLM_HTTP_405":
                return "提供商不支持该协议接口，请检查模型聊天协议配置";
            case "LLM_HTTP_524":
                return "提供商源站响应超时，本次已停止重试，请稍后再试";
            case "LLM_HTTP_429":
                return "提供商限流，请稍后重试";
            case "LLM_HTTP_400":
                // 400 = 请求体被上游判定为不合法，不等于"模型 ID 不存在"。
                // 具体原因只有上游错误体里才有（如 function/name cannot be empty），
                // 因此由调用方传入脱敏摘要，避免把用户引向错误的排查方向。
                return "提供商拒绝了请求，请检查模型与请求参数";
            default:
                break;
        }
        if (errorCode.startsWith("LLM_HTTP_5")) return "提供商服务异常，请稍后重试";
        return null;
    }

    /**
     * 沿异常链找到第一个带 errorCode 的 {@link LLMException} 并翻译。
     * Agent 循环会把 provider 异常包进自己的上下文异常里，直接看最外层拿不到错误码。
     */
    public static String friendlyMessage(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof LLMException llm) {
                if ("LLM_STREAM_INTERRUPTED".equals(llm.getErrorCode())
                        && StreamFailureClassifier.hasCause(llm, java.io.EOFException.class)) {
                    return "生成被中断：连接提前关闭，请重试";
                }
                String friendly = friendlyMessage(llm.getErrorCode());
                if (friendly != null) return friendly;
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * 判断错误链里是否有该 errorCode 的 {@link LLMException}。
     */
    public static boolean hasErrorCode(Throwable error, String errorCode) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof LLMException llm
                    && errorCode.equalsIgnoreCase(String.valueOf(llm.getErrorCode()))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 兜底文案：异常 message 往往是 {@code LLM request failed: NoRouteToHostException}
     * 这类英文类名拼接，对用户没有信息量，因此只在没有可翻译错误码时使用。
     *
     * <p>该文案会经 SSE 直接展示给用户，异常 message 里可能带上游响应片段，
     * 因此必须先脱敏再截断（需求 §6.5）。</p>
     */
    public static String fallbackDiagnostic(Throwable error, int maxMessageLength) {
        String simpleName = error.getClass().getSimpleName();
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return "AI 流式处理失败（" + simpleName + "），请重试。";
        }
        String sanitized = ProviderLogSanitizer.safeExcerpt(message.trim(), maxMessageLength);
        if (sanitized.isBlank()) {
            return "AI 流式处理失败（" + simpleName + "），请重试。";
        }
        return "AI 流式处理失败（" + simpleName + "）：" + sanitized;
    }

    /** 判断 message 是否像是客户端断连，而非上游故障。 */
    public static boolean isClientDisconnectMessage(String message) {
        if (message == null) return false;
        String normalized = message.toLowerCase(Locale.ROOT);
        return normalized.contains("broken pipe")
                || normalized.contains("connection reset")
                || normalized.contains("stream closed")
                || normalized.equals("canceled")
                || normalized.equals("cancelled");
    }
}
