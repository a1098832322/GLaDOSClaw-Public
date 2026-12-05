package com.zl.ai.gladosclaw.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 每人 Provider 账号存储（FR-TM-R03）。
 *
 * <p>密钥保密策略（满足"keyring / 环境变量引用 / 项目加密存储"三选一）：</p>
 * <ul>
 *   <li>{@code keySource="encrypted"}：API key 以 AES-256-GCM 加密落盘；
 *       主密钥存于 {@code team/.secret.key}（随机 256 位，POSIX 600 权限），
 *       绝不写入 config.json/日志/API 响应；</li>
 *   <li>{@code keySource="env:&lt;VAR&gt;"}：只存环境变量名，运行时读取，
 *       适合不想落任何密钥材料的部署。</li>
 * </ul>
 * <p>所有对外返回（REST/日志）一律脱敏，绝不回传密钥原文。</p>
 */
public final class ProviderAccountStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("team.accounts");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final String ENV_PREFIX = "env:";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    /** 单个用户的 Provider 账号绑定。密钥材料绝不出现在对外视图中。 */
    public static class Account {
        public String username;
        public String provider;
        public String accountId;
        public String modelPreference = "";
        public boolean enabled = true;
        /** encrypted（密文在 cipherText/iv）或 env:&lt;VAR&gt;（环境变量引用）。 */
        public String keySource = "encrypted";
        public String cipherText;
        public String iv;
    }

    public static class AccountFile {
        public List<Account> accounts = new ArrayList<>();
    }

    private final String workspace;
    private final SecretKey masterKey;
    private final SecureRandom random = new SecureRandom();

    public ProviderAccountStore(String workspace) {
        this.workspace = workspace;
        this.masterKey = loadOrCreateMasterKey();
    }

    private Path storeFile() {
        return Paths.get(workspace, "team", "provider-accounts.json");
    }

    private Path masterKeyFile() {
        return Paths.get(workspace, "team", ".secret.key");
    }

    // ==================== 账号 CRUD（密钥不回传） ====================

    /** 保存/更新本人账号绑定；apiKeyOrEnvRef 支持 {@code env:VAR} 形式的环境变量引用。 */
    public synchronized Account save(String username, String provider, String accountId,
                                     String modelPreference, String apiKeyOrEnvRef, boolean enabled) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        if (provider == null || provider.isBlank() || accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("provider 与 accountId 必填");
        }
        AccountFile file = load();
        Account account = file.accounts.stream()
                .filter(a -> username.equals(a.username) && accountId.equals(a.accountId))
                .findFirst().orElseGet(() -> {
                    Account created = new Account();
                    created.username = username;
                    file.accounts.add(created);
                    return created;
                });
        account.provider = provider.trim();
        account.accountId = accountId.trim();
        account.modelPreference = modelPreference == null ? "" : modelPreference.trim();
        account.enabled = enabled;

        String ref = apiKeyOrEnvRef == null ? "" : apiKeyOrEnvRef.trim();
        if (ref.isEmpty()) {
            account.keySource = "encrypted";
            account.cipherText = null;
            account.iv = null;
        } else if (ref.startsWith(ENV_PREFIX)) {
            if (ref.length() <= ENV_PREFIX.length()) {
                throw new IllegalArgumentException("env 引用必须带变量名（如 env:MY_KEY）");
            }
            account.keySource = ref; // env:VAR
            account.cipherText = null;
            account.iv = null;
        } else {
            byte[] iv = new byte[GCM_IV_BYTES];
            random.nextBytes(iv);
            account.keySource = "encrypted";
            account.iv = Base64.getEncoder().encodeToString(iv);
            account.cipherText = encrypt(ref, iv);
        }
        persist(file);
        logger.info("Provider account saved", Map.of(
                "username", username, "provider", account.provider,
                "account_id", account.accountId,
                "key_source", account.keySource.startsWith(ENV_PREFIX) ? "env" : account.keySource));
        return sanitized(account);
    }

    /** 查找本人账号（脱敏视图，绝不含密钥材料）。 */
    public Account find(String username, String accountId) {
        return load().accounts.stream()
                .filter(a -> username != null && username.equals(a.username)
                        && accountId != null && accountId.equals(a.accountId))
                .findFirst().orElse(null);
    }

    /** 本人账号列表（脱敏视图）。 */
    public List<Account> list(String username) {
        return load().accounts.stream()
                .filter(a -> username != null && username.equals(a.username))
                .toList();
    }

    public synchronized boolean delete(String username, String accountId) {
        AccountFile file = load();
        boolean removed = file.accounts.removeIf(a ->
                username != null && username.equals(a.username) && accountId.equals(a.accountId));
        if (removed) persist(file);
        return removed;
    }

    /**
     * 解析账号可用的 API key：env 引用实时读取，加密条目解密。
     * 失败返回 null（记日志但不泄露密钥材料）。
     */
    public String resolveKey(Account account) {
        if (account == null || !account.enabled) return null;
        try {
            if (account.keySource != null && account.keySource.startsWith(ENV_PREFIX)) {
                String varName = account.keySource.substring(ENV_PREFIX.length()).trim();
                String value = varName.isEmpty() ? null : System.getenv(varName);
                return value == null || value.isBlank() ? null : value;
            }
            if (account.cipherText == null || account.iv == null) return null;
            return decrypt(account.cipherText, Base64.getDecoder().decode(account.iv));
        } catch (Exception e) {
            logger.warn("Failed to resolve provider account key", Map.of(
                    "username", safe(account.username),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    /** 脱敏视图：不携带任何密钥材料。 */
    public static Account sanitized(Account account) {
        Account copy = new Account();
        copy.username = account.username;
        copy.provider = account.provider;
        copy.accountId = account.accountId;
        copy.modelPreference = account.modelPreference;
        copy.enabled = account.enabled;
        copy.keySource = account.keySource != null && account.keySource.startsWith(ENV_PREFIX)
                ? "env" : account.keySource;
        return copy;
    }

    // ==================== 加密与主密钥 ====================

    private AccountFile load() {
        Path file = storeFile();
        if (!Files.exists(file)) return new AccountFile();
        try {
            var read = AtomicJsonStore.readVersioned(file, MAPPER, 1, AccountFile.class);
            return read.data() == null ? new AccountFile() : read.data();
        } catch (Exception e) {
            logger.warn("Failed to load provider accounts; starting empty", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return new AccountFile();
        }
    }

    private void persist(AccountFile file) {
        try {
            AtomicJsonStore.writeVersioned(storeFile(), MAPPER, 1, file);
        } catch (Exception e) {
            logger.error("Failed to persist provider accounts", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 加载或创建主密钥（随机 256 位；POSIX 600 权限，Windows 回退默认权限）。 */
    private SecretKey loadOrCreateMasterKey() {
        try {
            Path file = masterKeyFile();
            if (Files.exists(file)) {
                byte[] keyBytes = Base64.getDecoder().decode(Files.readString(file).trim());
                return new SecretKeySpec(keyBytes, "AES");
            }
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            byte[] keyBytes = generator.generateKey().getEncoded();
            Files.createDirectories(file.getParent());
            Files.writeString(file, Base64.getEncoder().encodeToString(keyBytes));
            restrictPermissions(file);
            logger.info("Generated provider account master key", Map.of(
                    "file", file.toString(), "permissions", "owner-only"));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("无法初始化 Provider 账号主密钥", e);
        }
    }

    private void restrictPermissions(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows/不支持 POSIX 的文件系统：保留默认权限
        }
    }

    private String encrypt(String plaintext, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            throw new IllegalStateException("加密失败", e);
        }
    }

    private String decrypt(String base64Ciphertext, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(Base64.getDecoder().decode(base64Ciphertext));
            return new String(plain, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("解密失败（主密钥不匹配或数据损坏）", e);
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
