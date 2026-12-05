package com.zl.ai.gladosclaw.cron;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
/**
 * 定时任务实体类，表示一个定时任务的完整信息。
 * 
 * 核心属性：
 * - id：任务唯一标识符
 * - name：任务名称（用户友好的描述）
 * - enabled：任务启用状态（可暂停任务而不删除）
 * - schedule：调度配置（支持间隔和 cron 表达式）
 * - payload：任务负载（要执行的消息内容）
 * - state：任务运行状态（最后执行时间、下次执行时间等）
 * - createdAtMs：创建时间戳（毫秒）
 * - updatedAtMs：更新时间戳（毫秒）
 * - deleteAfterRun：执行后是否自动删除（一次性任务）
 * 
 * 使用场景：
 * - 定期消息发送
 * - 一次性定时任务
 * - 循环执行任务
 * 
 * 序列化说明：
 * - 使用 Jackson 进行 JSON 序列化
 * - 空字段不会被序列化（JsonInclude.NON_NULL）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CronJob {

    private String id;              // 任务唯一标识符
    private String name;            // 任务名称
    private boolean enabled = true; // 任务启用状态（默认启用）
    private CronSchedule schedule;  // 调度配置
    private CronPayload payload;    // 任务负载
    private CronJobState state;     // 任务运行状态
    private long createdAtMs;       // 创建时间戳（毫秒）
    private long updatedAtMs;       // 更新时间戳（毫秒）
    /** 独立于权限块的任务配置 revision；老 jobs.json 缺省为 0。 */
    private int revision;
    private boolean deleteAfterRun; // 执行后是否自动删除

    // ---- R-C1/R-C2/R-C4 新增字段（全部 @JsonInclude(NON_NULL)，不污染老文件） ----
    /** 执行超时（毫秒），默认 10 分钟，允许 1 分钟 ~ 2 小时（R-C1）。 */
    private Long timeoutMs;
    /** 失败重试次数，默认 2（R-C2）。 */
    private Integer maxRetries;
    /** 重试初始退避（毫秒），默认 60s，指数退避上限 30 分钟（R-C2）。 */
    private Long retryBackoffMs;
    /** 任务级权限块；null = 继承全局（R-C4）。 */
    private CronPermission permission;
    /** 优先级：high / medium / low（R-C6 看板列内排序，默认 high）。 */
    private String priority = "high";
    /** Stable column order; lower values render first. */
    private int sortOrder;

    /**
     * 构造函数，初始化任务状态。
     */
    public CronJob() {
        this.state = new CronJobState();
    }

    public long effectiveTimeoutMs() {
        if (timeoutMs == null) return DEFAULT_TIMEOUT_MS;
        return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs));
    }

    public int effectiveMaxRetries() {
        return maxRetries == null ? DEFAULT_MAX_RETRIES : Math.max(0, Math.min(10, maxRetries));
    }

    public long effectiveRetryBackoffMs() {
        return retryBackoffMs == null || retryBackoffMs <= 0
                ? DEFAULT_RETRY_BACKOFF_MS : Math.min(MAX_RETRY_BACKOFF_MS, retryBackoffMs);
    }

    public static final long DEFAULT_TIMEOUT_MS = 10 * 60 * 1000L;
    public static final long MIN_TIMEOUT_MS = 60 * 1000L;
    public static final long MAX_TIMEOUT_MS = 2 * 60 * 60 * 1000L;
    public static final int DEFAULT_MAX_RETRIES = 2;
    public static final long DEFAULT_RETRY_BACKOFF_MS = 60 * 1000L;
    public static final long MAX_RETRY_BACKOFF_MS = 30 * 60 * 1000L;

}
