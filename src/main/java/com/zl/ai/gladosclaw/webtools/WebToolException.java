package com.zl.ai.gladosclaw.webtools;

/**
 * 网络工具执行异常。
 *
 * <p>统一承载「描述符校验失败、参数缺失、网络错误、服务端状态码映射」等可读错误。
 * 可选携带 HTTP 状态码，便于 REST 层决定返回码（例如 409 需要确认、502 上游失败）。</p>
 *
 * <p>约定：异常消息中<b>不得</b>包含 API Key 等敏感值；引擎在抛出前统一脱敏。</p>
 */
public class WebToolException extends Exception {

    /** 上游 HTTP 状态码；非 HTTP 错误时为 null。 */
    private final Integer httpStatus;

    public WebToolException(String message) {
        super(message);
        this.httpStatus = null;
    }

    public WebToolException(String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = null;
    }

    public WebToolException(String message, Integer httpStatus, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
    }

    /** 不带 cause 的 HTTP 状态异常。 */
    public WebToolException(String message, Integer httpStatus) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public Integer getHttpStatus() {
        return httpStatus;
    }
}
