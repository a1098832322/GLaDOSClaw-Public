package com.zl.ai.gladosclaw.config;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 消息通道配置类
 * 支持多个消息平台：Telegram、Discord、WhatsApp、飞书、钉钉、QQ、MaixCam
 */
@Data
public class ChannelsConfig {

    private DingTalkConfig dingtalk;

    public ChannelsConfig() {
        this.dingtalk = new DingTalkConfig();
    }

    /**
     * 钉钉通道配置类
     */
    @Data
    public static class DingTalkConfig {
        private boolean enabled;
        private String clientId;
        private String clientSecret;
        private String webhook;
        private String connectionMode;
        private List<String> allowFrom;
        private boolean streamMode = true;

        public DingTalkConfig() {
            this.enabled = false;
            this.connectionMode = "stream";
            this.allowFrom = new ArrayList<>();
        }
    }
}
