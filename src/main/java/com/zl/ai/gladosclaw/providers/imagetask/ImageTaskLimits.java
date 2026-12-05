package com.zl.ai.gladosclaw.providers.imagetask;

/**
 * 异步生图的服务端硬上限与默认值（需求 §9.3：管理员配置可以收紧，
 * 不允许无上限放宽）。
 *
 * <p>所有配置值在运行前必须经 {@link #clampIntervalMs}/{@link #clampTimeoutMs}/
 * {@link #clampMaxAttempts} 收口；未配置时使用默认值。</p>
 */
public final class ImageTaskLimits {

    private ImageTaskLimits() {}

    /** 轮询间隔下限：防止配置把供应商轮询接口打成自挡板。 */
    public static final long MIN_INTERVAL_MS = 200;
    /** 轮询间隔上限：超过没有意义，长等待应体现在总时长上。 */
    public static final long MAX_INTERVAL_MS = 30_000;
    /** 未配置时的默认轮询间隔（需求样例：2-5 秒）。 */
    public static final long DEFAULT_INTERVAL_MS = 2_000;

    /** 单次生图总等待下限。 */
    public static final long MIN_TIMEOUT_MS = 5_000;
    /** 单次生图总等待硬上限（10 分钟）：首期阻塞调用线程，必须有界。 */
    public static final long MAX_TIMEOUT_MS = 600_000;
    /** 未配置时的默认总等待（与既有 DashScope 轮询的 300s 对齐）。 */
    public static final long DEFAULT_TIMEOUT_MS = 300_000;

    /** 轮询次数下限。 */
    public static final int MIN_MAX_ATTEMPTS = 1;
    /** 轮询次数硬上限：防止极小间隔 + 极大次数绕过总时长。 */
    public static final int MAX_ATTEMPTS = 1_000;
    /** 未配置时的默认轮询次数。 */
    public static final int DEFAULT_MAX_ATTEMPTS = 100;

    /** 单次生图结果图片数上限（与 ImageGenerationRequest.effectiveCount 对齐）。 */
    public static final int MAX_IMAGES = 4;

    /** 网络瞬断时轮询 GET 的最大重试跳数（计入 attempts，不单独扩容）。 */
    public static final int MAX_POLL_RETRY_BACKOFF_MS = 30_000;

    /** 全局同时进行的异步生图任务上限（需求 §9.3：任务在调用线程内阻塞执行，必须有界）。 */
    public static final int MAX_CONCURRENT_TASKS = 4;

    /**
     * 单次生图批次图片总字节数上限（需求 §9.3：最大总字节数）：多张图片
     * 分别合规也可能合计超限；同步/异步统一资产链路共用此上限。
     */
    public static final long MAX_BATCH_TOTAL_BYTES = 16L * 1024 * 1024;

    /** 图片下载（幂等 GET）最大尝试次数，含首次；仅对 429/5xx/网络瞬断重试。 */
    public static final int MAX_DOWNLOAD_ATTEMPTS = 3;
    /** 下载重试退避上限：退避与重试都必须落在下载截止时间内。 */
    public static final long MAX_DOWNLOAD_RETRY_BACKOFF_MS = 5_000;

    public static long clampIntervalMs(Long configured) {
        if (configured == null || configured < MIN_INTERVAL_MS) return DEFAULT_INTERVAL_MS;
        return Math.min(configured, MAX_INTERVAL_MS);
    }

    public static long clampTimeoutMs(Long configured) {
        if (configured == null || configured < MIN_TIMEOUT_MS) return DEFAULT_TIMEOUT_MS;
        return Math.min(configured, MAX_TIMEOUT_MS);
    }

    public static int clampMaxAttempts(Integer configured) {
        if (configured == null) return DEFAULT_MAX_ATTEMPTS;
        return Math.max(MIN_MAX_ATTEMPTS, Math.min(configured, MAX_ATTEMPTS));
    }
}
