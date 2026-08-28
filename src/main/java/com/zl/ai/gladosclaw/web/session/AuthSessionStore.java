package com.zl.ai.gladosclaw.web.session;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Web Console 会话存储（P1-AUTH-01 整改）。
 *
 * <p>登录成功后签发随机高熵不透明 Token（SecureRandom 32 字节 → Base64URL），
 * 服务端仅保存 Token 的 SHA-256 哈希，Token 本身不可逆推回凭证。
 * 支持绝对过期、空闲过期与按用户撤销。</p>
 *
 * <p>本会话为内存态存储（进程重启即失效，可接受）；后续可通过
 * AtomicJsonStore 落盘实现跨重启会话保持。</p>
 */
public class AuthSessionStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** 生成原始 Token 的字节数（32 字节 = 256 位熵） */
    private static final int TOKEN_BYTES = 32;

    /** 每个用户最大并发会话数，超出撤销最旧会话 */
    private static final int MAX_SESSIONS_PER_USER = 20;

    /** 摊销清理阈值：会话数超过该值时清理过期项 */
    private static final int CLEANUP_THRESHOLD = 5000;

    private final SecureRandom secureRandom = new SecureRandom();

    /** tokenHash(SHA-256) -> 会话记录 */
    private final ConcurrentHashMap<String, SessionRecord> sessions = new ConcurrentHashMap<>();

    /** 单调递增序号：用于同毫秒创建的会话也能稳定判断"谁更旧"（淘汰语义确定性） */
    private final AtomicLong seqCounter = new AtomicLong();

    private final long sessionTtlMillis;
    private final long idleTimeoutMillis;

    public AuthSessionStore(long sessionTtlMillis, long idleTimeoutMillis) {
        this.sessionTtlMillis = sessionTtlMillis;
        this.idleTimeoutMillis = idleTimeoutMillis;
    }

    /** Browser-only credentials; neither value is retained in plaintext by the server. */
    public record BrowserSession(String token, String csrfToken) { }

    /** 会话记录（不可变）；seq 为创建时的单调序号，用于同毫秒创建时确定先后 */
    public record SessionRecord(String username, long createdAtMillis, long lastUsedAtMillis,
                                long expiresAtMillis, String csrfTokenHash, String clientIp, long seq) {
        boolean expired(long now, long idleMillis) {
            return now > expiresAtMillis || now - lastUsedAtMillis > idleMillis;
        }
    }

    /**
     * 为用户创建新会话，返回不透明 Token（仅此一次可见，服务端只存哈希）。
     */
    public String create(String username) {
        return createSession(username, null).token();
    }

    /**
     * Creates a browser session with a separate CSRF secret.  The session token
     * is delivered in an HttpOnly cookie while the CSRF value is readable only
     * to same-origin JavaScript and is checked server-side for unsafe methods.
     */
    public BrowserSession createBrowserSession(String username) {
        byte[] csrfBytes = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(csrfBytes);
        String csrfToken = Base64.getUrlEncoder().withoutPadding().encodeToString(csrfBytes);
        String token = createSession(username, hash(csrfToken)).token();
        return new BrowserSession(token, csrfToken);
    }

    private BrowserSession createSession(String username, String csrfTokenHash) {
        amortizedCleanup();
        byte[] raw = new byte[TOKEN_BYTES];
        secureRandom.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long now = System.currentTimeMillis();
        sessions.put(hash(token), new SessionRecord(username, now, now, now + sessionTtlMillis, csrfTokenHash, null,
                seqCounter.incrementAndGet()));
        evictOldestIfNeeded(username);
        return new BrowserSession(token, null);
    }

    /**
     * 校验 Token 是否有效。
     *
     * @return 有效时返回用户名，否则返回 empty
     */
    public Optional<String> validate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = hash(rawToken);
        SessionRecord record = sessions.get(tokenHash);
        if (record == null) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        if (record.expired(now, idleTimeoutMillis)) {
            sessions.remove(tokenHash);
            return Optional.empty();
        }
        updateLastUsed(tokenHash, record, now);
        return Optional.of(record.username());
    }

    /** Validates the CSRF secret paired with a browser session in constant time. */
    public boolean validateCsrfToken(String rawToken, String rawCsrfToken) {
        if (rawToken == null || rawToken.isBlank() || rawCsrfToken == null || rawCsrfToken.isBlank()) {
            return false;
        }
        SessionRecord record = sessions.get(hash(rawToken));
        if (record == null || record.csrfTokenHash() == null) {
            return false;
        }
        return MessageDigest.isEqual(record.csrfTokenHash().getBytes(StandardCharsets.US_ASCII),
                hash(rawCsrfToken).getBytes(StandardCharsets.US_ASCII));
    }

    private void updateLastUsed(String tokenHash, SessionRecord record, long now) {
        // 更新最后使用时间（滑动空闲过期）；seq 与 CSRF secret 保持不变。
        sessions.put(tokenHash, new SessionRecord(record.username(), record.createdAtMillis(),
                now, record.expiresAtMillis(), record.csrfTokenHash(), record.clientIp(), record.seq()));
    }

    /**
     * 撤销单个 Token。
     */
    public void revoke(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        sessions.remove(hash(rawToken));
    }

    /**
     * 撤销某用户的所有会话（如密码修改后）。
     */
    public void revokeAllFor(String username) {
        sessions.entrySet().removeIf(e -> e.getValue().username().equals(username));
    }

    /** 当前活动会话数（含过期未清理项） */
    public int activeCount() {
        return sessions.size();
    }

    /** 摊销清理：超过阈值时移除所有过期会话 */
    private void amortizedCleanup() {
        if (sessions.size() < CLEANUP_THRESHOLD) {
            return;
        }
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().expired(now, idleTimeoutMillis));
    }

    /** 每用户会话数超限时撤销最旧的 */
    private void evictOldestIfNeeded(String username) {
        long count = sessions.values().stream().filter(r -> r.username().equals(username)).count();
        if (count <= MAX_SESSIONS_PER_USER) {
            return;
        }
        // 精确挑选该用户最旧的会话：先比 createdAtMillis，同毫秒时再比创建序号 seq。
        // ConcurrentHashMap 迭代无序，绝不能直接"取第一个匹配项"，否则可能误踢刚创建的新会话。
        String oldestTokenHash = null;
        long oldestCreated = Long.MAX_VALUE;
        long oldestSeq = Long.MAX_VALUE;
        for (Map.Entry<String, SessionRecord> e : sessions.entrySet()) {
            SessionRecord r = e.getValue();
            if (r.username().equals(username)
                    && (r.createdAtMillis() < oldestCreated
                        || (r.createdAtMillis() == oldestCreated && r.seq() < oldestSeq))) {
                oldestCreated = r.createdAtMillis();
                oldestSeq = r.seq();
                oldestTokenHash = e.getKey();
            }
        }
        if (oldestTokenHash != null) {
            sessions.remove(oldestTokenHash);
        }
    }

    /** 计算 Token 的 SHA-256 十六进制哈希 */
    private static String hash(String token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 一定存在；理论上不可达
            logger.error("SHA-256 unavailable", Map.of("error", e.getMessage()));
            return token;
        }
    }
}
