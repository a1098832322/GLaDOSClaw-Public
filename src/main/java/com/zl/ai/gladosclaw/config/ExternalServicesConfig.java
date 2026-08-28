package com.zl.ai.gladosclaw.config;

/**
 * 外部服务配置。
 */
public class ExternalServicesConfig {

    /** 反馈服务器地址。 */
    private String feedbackServerUrl = "http://127.0.0.1:10087";

    public String getFeedbackServerUrl() {
        return feedbackServerUrl;
    }

    public void setFeedbackServerUrl(String feedbackServerUrl) {
        this.feedbackServerUrl = feedbackServerUrl;
    }
}
