package com.zl.ai.gladosclaw.providers.adapter;

/**
 * 协议能力声明（需求 §4.2）：调用方据此决定是否需要轮询、能否取消、是否需要
 * 额外上传步骤，而<b>不是</b>按协议名写 switch。
 *
 * @param encoding       请求编码（json / multipart）
 * @param resultInSubmit 提交响应里是否直接带结果（同步协议 true，异步协议 false）
 * @param supportsPoll   是否需要/支持任务轮询
 * @param supportsCancel 是否支持向供应商取消任务
 *                       （Phase 0 清点结论：<b>七个协议当前全部为 false</b>，
 *                       取消一律是本地停止轮询，不得伪称已通知上游）
 * @param supportsMask   是否原生支持遮罩编辑（仅 openai_images）
 */
public record AdapterCapabilities(String encoding, boolean resultInSubmit, boolean supportsPoll,
                                  boolean supportsCancel, boolean supportsMask) {

    public static final String ENCODING_JSON = "json";
    public static final String ENCODING_MULTIPART = "multipart";

    /** 同步 JSON 协议（结果直出、无轮询、无遮罩）。 */
    public static AdapterCapabilities syncJson() {
        return new AdapterCapabilities(ENCODING_JSON, true, false, false, false);
    }

    /** 异步 JSON 协议（先提交后轮询）。 */
    public static AdapterCapabilities asyncJson() {
        return new AdapterCapabilities(ENCODING_JSON, false, true, false, false);
    }
}
