package com.zl.ai.gladosclaw.web.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link AuthSessionStore} 每用户会话上限淘汰语义：
 * 超限时必须撤销该用户真正最旧的会话（先按 createdAtMillis、同毫秒按创建序号），
 * 而不是依赖 ConcurrentHashMap 无序迭代的任意项；且淘汰按用户隔离。
 */
class AuthSessionStoreTest {

    private static final int MAX_SESSIONS_PER_USER = 20;

    private AuthSessionStore newStore() {
        // TTL / 空闲超时取一个很大的值，避免测试期间会话自然过期干扰淘汰验证
        return new AuthSessionStore(60L * 60 * 1000, 60L * 60 * 1000);
    }

    @Test
    void evictsTrulyOldestSessionWhenOverLimit() {
        AuthSessionStore store = newStore();

        // 先建立 20 个会话，记录最旧的（第一个）token
        String oldestToken = null;
        for (int i = 0; i < MAX_SESSIONS_PER_USER; i++) {
            String token = store.create("alice");
            if (i == 0) oldestToken = token;
        }
        assertEquals(MAX_SESSIONS_PER_USER, store.activeCount());
        assertTrue(store.validate(oldestToken).isPresent(), "前 20 个会话都有效");

        // 第 21 个会话触发淘汰：最旧 token 应被撤销，新 token 有效
        String newestToken = store.create("alice");
        assertEquals(MAX_SESSIONS_PER_USER, store.activeCount());
        assertTrue(store.validate(oldestToken).isEmpty(), "最旧会话应被淘汰");
        assertTrue(store.validate(newestToken).isPresent(), "新会话应有效");
    }

    @Test
    void evictionIsIsolatedPerUser() {
        AuthSessionStore store = newStore();

        // alice 占满上限，记录其最旧会话
        String aliceOldest = null;
        for (int i = 0; i < MAX_SESSIONS_PER_USER; i++) {
            String token = store.create("alice");
            if (i == 0) aliceOldest = token;
        }
        // bob 的会话不应挤掉 alice 的
        String bobToken = store.create("bob");
        assertTrue(store.validate(aliceOldest).isPresent(), "alice 会话不受 bob 影响");

        // bob 超过上限时只淘汰 bob 自己的最旧会话（bobToken），alice 不受影响
        for (int i = 0; i < MAX_SESSIONS_PER_USER; i++) {
            store.create("bob");
        }
        assertTrue(store.validate(bobToken).isEmpty(), "bob 最旧会话被淘汰");
        assertTrue(store.validate(aliceOldest).isPresent(), "alice 会话仍有效");
    }
}
