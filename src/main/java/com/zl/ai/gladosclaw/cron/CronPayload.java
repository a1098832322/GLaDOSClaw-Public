package com.zl.ai.gladosclaw.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
/**
 * 定时任务负载类
 * 定义任务执行时的具体内容和目标信息
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronPayload {

    private String kind;
    private String message;
    private String channel;
    private String to;
    /** 会话归属（R-C8）：fresh（默认，每次新会话）/ persist（沿用会话累积上下文）。 */
    private String threadMode;

    public CronPayload() {}

    public CronPayload(String message, String channel, String to) {
        this.kind = "agent_turn";
        this.message = message;
        this.channel = channel;
        this.to = to;
        this.threadMode = "fresh";
    }

    /** fresh 默认；persist 沿用同一会话。 */
    public String effectiveThreadMode() {
        return "persist".equals(threadMode) ? "persist" : "fresh";
    }

}
