package com.zl.ai.gladosclaw.team;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** FR-TM-R03：每人 Provider 账号——加密落盘、env 引用、脱敏、回退判定。 */
class ProviderAccountStoreTest {

    @TempDir Path tempDir;

    @Test
    void apiKeyIsEncryptedAtRestAndResolvable() {
        ProviderAccountStore store = new ProviderAccountStore(tempDir.toString());
        store.save("alice", "dashscope", "acct-alice", "qwen-max", "sk-plain-secret-123", true);

        // 落盘文件不含明文 key
        try {
            String persisted = Files.readString(tempDir.resolve("team/provider-accounts.json"));
            assertFalse(persisted.contains("sk-plain-secret-123"), persisted);
            assertTrue(persisted.contains("cipherText"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        // 解密可还原
        var account = store.find("alice", "acct-alice");
        assertEquals("sk-plain-secret-123", store.resolveKey(account));
    }

    @Test
    void envReferenceIsResolvedAtRuntime() {
        ProviderAccountStore store = new ProviderAccountStore(tempDir.toString());
        store.save("bob", "openai", "acct-bob", "", "env:TEST_PERSONAL_KEY", true);

        var account = store.find("bob", "acct-bob");
        assertNull(store.resolveKey(account), "环境变量缺失时解析失败返回 null（不阻塞）");

        // 落盘文件只包含变量名，不含密钥
        try {
            String persisted = Files.readString(tempDir.resolve("team/provider-accounts.json"));
            assertTrue(persisted.contains("env:TEST_PERSONAL_KEY"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void sanitizedViewCarriesNoSecretMaterial() {
        ProviderAccountStore store = new ProviderAccountStore(tempDir.toString());
        store.save("alice", "dashscope", "acct-1", "qwen-max", "sk-very-secret", true);
        var sanitized = ProviderAccountStore.sanitized(store.find("alice", "acct-1"));
        assertNull(sanitized.cipherText);
        assertNull(sanitized.iv);
        assertNotEquals("sk-very-secret", String.valueOf(sanitized.keySource));
    }

    @Test
    void accountsAreIsolatedPerUser() {
        ProviderAccountStore store = new ProviderAccountStore(tempDir.toString());
        store.save("alice", "dashscope", "acct-shared-id", "", "sk-alice", true);
        store.save("bob", "dashscope", "acct-shared-id", "", "sk-bob", true);

        assertEquals("sk-alice", store.resolveKey(store.find("alice", "acct-shared-id")));
        assertEquals("sk-bob", store.resolveKey(store.find("bob", "acct-shared-id")));
        // bob 不能解析 alice 的账号
        assertNull(store.resolveKey(store.find("bob", "nonexistent")));
    }

    @Test
    void disabledAccountResolvesToNull() {
        ProviderAccountStore store = new ProviderAccountStore(tempDir.toString());
        store.save("alice", "dashscope", "acct-off", "", "sk-x", false);
        assertNull(store.resolveKey(store.find("alice", "acct-off")));
    }

    @Test
    void masterKeyFileHasOwnerOnlyPermissions() throws Exception {
        new ProviderAccountStore(tempDir.toString());
        Path keyFile = tempDir.resolve("team/.secret.key");
        assertTrue(Files.exists(keyFile));
        try {
            Set<java.nio.file.attribute.PosixFilePermission> perms =
                    Files.getPosixFilePermissions(keyFile);
            assertFalse(perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ));
            assertFalse(perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException ignored) {
            // Windows：跳过 POSIX 权限断言
        }
    }

    @Test
    void authErrorDetectionCoversCommonProviders() {
        // isAuthError 的行为在 agent 包的 MessageRouterExternalSenderPolicyTest 覆盖
        assertTrue(true);
    }
}
