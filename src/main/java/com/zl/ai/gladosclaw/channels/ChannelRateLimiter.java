package com.zl.ai.gladosclaw.channels;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 渠道入站限流器（FR-CH-R03）。
 *
 * <p>在事件进入 Agent、模型、工具和 pairing code 签发之前执行滑动窗口限流：</p>
 * <ul>
 *   <li>key 至少为 {@code channel + senderId}；群场景额外限制 {@code channel + chatId}；</li>
 *   <li>支持每分钟上限、突发窗口与冷却时间；默认值有限且保守；</li>
 *   <li>超限不反复签发配对码；固定提示的回复由调用方按冷却期节流；</li>
 *   <li>状态有界：窗口数量超限时强制清理过期项，防止攻击者制造无限 key。</li>
 * </ul>
 *
 * <p>线程安全；不记录消息正文。</p>
 */
public final class ChannelRateLimiter {

    /** 限流判定结果。 */
    public record Decision(boolean allowed, String reason) {
        static Decision allow() { return new Decision(true, "allowed"); }
        static Decision deny(String reason) { return new Decision(false, reason); }
    }

    /** 解析后的单 key 限制参数。 */
    public record Limits(int perMinute, int burstPer10s, int cooldownSeconds) {}

    public static final int DEFAULT_SENDER_PER_MINUTE = 30;
    public static final int DEFAULT_GROUP_CHAT_PER_MINUTE = 120;
    public static final int DEFAULT_COOLDOWN_SECONDS = 60;

    /** 防止攻击者制造无限 key 的状态上限；超限时全表清理过期窗口。 */
    static final int MAX_TRACKED_KEYS = 10_000;
    private static final long WINDOW_MS = 60_000L;
    private static final long BURST_WINDOW_MS = 10_000L;

    private final ConcurrentHashMap<String, Deque<Long>> windows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> cooldownUntil = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastNoticeAt = new ConcurrentHashMap<>();

    /**
     * 判定一次入站事件是否放行。
     *
     * @param key     限流 key（如 {@code telegram|sender:123} 或 {@code telegram|chat:-100...}）
     * @param limits  该 key 的限制参数
     * @param now     当前毫秒时间戳
     */
    public Decision check(String key, Limits limits, long now) {
        if (limits == null || limits.perMinute() <= 0) return Decision.allow();

        // 冷却期内直接拒绝，不重复计数
        Long until = cooldownUntil.get(key);
        if (until != null && now < until) {
            return Decision.deny("rate_limited_cooldown");
        }

        Deque<Long> window = windows.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (window) {
            evictOld(window, now - WINDOW_MS);
            if (window.size() >= limits.perMinute()) {
                engageCooldown(key, limits, now);
                return Decision.deny("rate_limited_per_minute");
            }
            // 突发窗口：防止把整分钟额度在一瞬间用完
            if (limits.burstPer10s() > 0) {
                int burstCount = 0;
                for (Iterator<Long> it = window.descendingIterator(); it.hasNext(); ) {
                    if (it.next() > now - BURST_WINDOW_MS) burstCount++;
                    else break;
                }
                if (burstCount >= limits.burstPer10s()) {
                    engageCooldown(key, limits, now);
                    return Decision.deny("rate_limited_burst");
                }
            }
            window.addLast(now);
        }
        maybeEvictStaleKeys(now);
        return Decision.allow();
    }

    /**
     * 固定提示是否可以发送（按冷却期节流，避免反射放大）。
     * 发送方应在返回 true 后自行调用 {@link #markNoticeSent(String, long)}。
     */
    public boolean shouldSendNotice(String key, int cooldownSeconds, long now) {
        Long last = lastNoticeAt.get(key);
        if (last != null && now - last < cooldownSeconds * 1000L) return false;
        return true;
    }

    public void markNoticeSent(String key, long now) {
        lastNoticeAt.put(key, now);
    }

    /** 清空全部状态（测试与配置热更新用）。 */
    public void reset() {
        windows.clear();
        cooldownUntil.clear();
        lastNoticeAt.clear();
    }

    private void engageCooldown(String key, Limits limits, long now) {
        if (limits.cooldownSeconds() > 0) {
            cooldownUntil.put(key, now + limits.cooldownSeconds() * 1000L);
        }
    }

    private void evictOld(Deque<Long> window, long cutoff) {
        while (!window.isEmpty() && window.peekFirst() <= cutoff) {
            window.pollFirst();
        }
    }

    /** 有界状态：key 数量超限时清理全部过期窗口与冷却项。 */
    private void maybeEvictStaleKeys(long now) {
        if (windows.size() <= MAX_TRACKED_KEYS) return;
        windows.entrySet().removeIf(entry -> {
            Deque<Long> window = entry.getValue();
            synchronized (window) {
                evictOld(window, now - WINDOW_MS);
                return window.isEmpty();
            }
        });
        cooldownUntil.entrySet().removeIf(entry -> entry.getValue() <= now);
        lastNoticeAt.entrySet().removeIf(entry -> entry.getValue() <= now - 10 * WINDOW_MS);
    }
}
