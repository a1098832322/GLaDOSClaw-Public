package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 独立于安全权限审批的生图/生视频费用确认服务。
 *
 * <p>安全权限决定“是否允许这项网络副作用”，本服务决定“用户是否愿意承担这次媒体生成费用”。
 * 两者必须分别作答，且会话授权只作用于同一会话、同一种媒体。</p>
 */
public final class MediaGenerationConfirmationService {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.media-confirmation");
    public static final int DEFAULT_TIMEOUT_MINUTES = 5;

    public enum MediaKind { IMAGE, VIDEO }
    public enum Decision { ONCE, SESSION, DENIED }

    public static final class PendingConfirmation {
        public final String id = UUID.randomUUID().toString();
        public final String sessionKey;
        public final MediaKind kind;
        public final String tool;
        public final String model;
        public final String prompt;
        public final String cost;
        public final boolean costKnown;
        public final String summary;
        public final long createdAt;
        public final long expiresAt;
        private final CompletableFuture<Decision> decision = new CompletableFuture<>();

        private PendingConfirmation(String sessionKey, MediaKind kind, String tool, String model,
                                    String prompt, String cost, boolean costKnown, String summary,
                                    long timeoutMillis) {
            this.sessionKey = sessionKey == null ? "" : sessionKey;
            this.kind = kind == null ? MediaKind.IMAGE : kind;
            this.tool = tool == null ? "" : tool;
            this.model = model == null ? "" : model;
            this.prompt = prompt == null ? "" : prompt;
            this.cost = cost == null || cost.isBlank() ? "费用未知" : cost;
            this.costKnown = costKnown;
            this.summary = summary == null ? "" : summary;
            this.createdAt = System.currentTimeMillis();
            this.expiresAt = timeoutMillis > 0 ? createdAt + timeoutMillis : 0L;
        }
    }

    private final ConcurrentHashMap<String, PendingConfirmation> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> sessionGrants = new ConcurrentHashMap<>();
    private volatile long timeoutMillis = TimeUnit.MINUTES.toMillis(DEFAULT_TIMEOUT_MINUTES);
    private volatile Consumer<PendingConfirmation> onPending;

    public void setTimeoutMinutes(int minutes) {
        timeoutMillis = TimeUnit.MINUTES.toMillis(Math.max(0, minutes));
    }

    public void setOnPending(Consumer<PendingConfirmation> listener) {
        onPending = listener;
    }

    public Decision request(String sessionKey, MediaKind kind, String tool, String model,
                            String prompt, String cost, boolean costKnown, String summary,
                            CancellationToken token) {
        String grantKey = grantKey(sessionKey, kind);
        if (sessionGrants.containsKey(grantKey)) return Decision.SESSION;
        PendingConfirmation confirmation = new PendingConfirmation(sessionKey, kind, tool, model,
                prompt, cost, costKnown, summary, timeoutMillis);
        pending.put(confirmation.id, confirmation);
        CancellationToken.Registration cancellation = token == null
                ? () -> { }
                : token.onCancel(() -> confirmation.decision.complete(Decision.DENIED));
        Consumer<PendingConfirmation> listener = onPending;
        if (listener != null) {
            try { listener.accept(confirmation); } catch (RuntimeException ignored) { }
        }
        try {
            Decision result = timeoutMillis > 0
                    ? confirmation.decision.get(timeoutMillis, TimeUnit.MILLISECONDS)
                    : confirmation.decision.get();
            if (result == Decision.SESSION) sessionGrants.put(grantKey, Boolean.TRUE);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.DENIED;
        } catch (TimeoutException e) {
            logger.info("Media generation confirmation timed out", Map.of("id", confirmation.id));
            return Decision.DENIED;
        } catch (Exception e) {
            return Decision.DENIED;
        } finally {
            cancellation.close();
            pending.remove(confirmation.id, confirmation);
        }
    }

    public boolean resolve(String id, Decision decision) {
        if (id == null || decision == null) return false;
        PendingConfirmation confirmation = pending.get(id);
        if (confirmation == null) return false;
        boolean resolved = confirmation.decision.complete(decision);
        if (resolved && decision == Decision.SESSION) {
            sessionGrants.put(grantKey(confirmation.sessionKey, confirmation.kind), Boolean.TRUE);
        }
        return resolved;
    }

    public boolean cancel(String id) {
        return resolve(id, Decision.DENIED);
    }

    public Collection<PendingConfirmation> getPending() {
        return List.copyOf(pending.values());
    }

    public List<PendingConfirmation> getPendingFor(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return new ArrayList<>(pending.values());
        return pending.values().stream().filter(item -> sessionKey.equals(item.sessionKey)).toList();
    }

    public void cancelForSession(String sessionKey) {
        if (sessionKey == null) return;
        pending.values().stream().filter(item -> sessionKey.equals(item.sessionKey))
                .forEach(item -> cancel(item.id));
    }

    private static String grantKey(String sessionKey, MediaKind kind) {
        return (sessionKey == null ? "" : sessionKey) + "\u0000" + (kind == null ? MediaKind.IMAGE : kind);
    }
}
