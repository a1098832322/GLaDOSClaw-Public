package com.zl.ai.gladosclaw.config;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
/**
 * 外部服务配置。
 */
public class ExternalServicesConfig {

    /**
     * 默认反馈服务器地址（本机控制台独立端口）。
     *
     * <p>作为命名常量集中管理（QUAL-P2-12），避免端口号以字面量散落多处漂移；
     * 默认值本身属于产品决策，保持与历史行为一致。</p>
     */
    public static final String DEFAULT_FEEDBACK_SERVER_URL = "http://127.0.0.1:10087";

    /** 反馈服务器地址。 */
    private String feedbackServerUrl = DEFAULT_FEEDBACK_SERVER_URL;

}
