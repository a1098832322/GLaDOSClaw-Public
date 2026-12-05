package com.zl.ai.gladosclaw.share;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * 分享加密的唯一实现（设计 §4）：口令 → PBKDF2-HMAC-SHA256 → KEK，
 * 随机 DEK 加密内容，KEK 包裹 DEK 落进信封 {@code keys[0].wrap}。
 *
 * <p>口令以 {@code char[]} 传入，派生后立即清零；不写入任何日志或异常消息。
 * GCM tag 失败与口令错误统一抛 {@code SHARE_PASSWORD_WRONG}，避免口令 oracle
 * （设计 §4.4）。</p>
 */
public class ShareCipher {

    private static final int GCM_TAG_BITS = 128;

    private final SecureRandom random;

    public ShareCipher() {
        this(new SecureRandom());
    }

    /** 测试注入固定随机源。 */
    ShareCipher(SecureRandom random) {
        this.random = random;
    }

    // ==================== AAD（设计 §3.3，与 share-decrypt.html 逐字节一致） ====================

    static String payloadAad(String payloadIdB64) {
        return ShareValidation.MAGIC + "\n" + ShareValidation.FORMAT_V1 + "\n"
                + payloadIdB64 + "\npayload";
    }

    static String wrapAad(String payloadIdB64, int iterations, String saltB64) {
        return ShareValidation.MAGIC + "\n" + ShareValidation.FORMAT_V1 + "\n"
                + payloadIdB64 + "\nkey\npassword\n" + iterations + "\n" + saltB64;
    }

    // ==================== 加密 ====================

    /**
     * 加密明文 payload。口令为空（长度 0）时生成 26 字符 Base32 随机口令。
     *
     * @return 信封与口令（口令是明文 char[]，调用方负责展示与清零）
     */
    public Encrypted encrypt(String plaintext, char[] password) {
        // 自定义口令先校验；空口令留给下面生成随机口令
        ShareValidation.checkCustomPassword(password);
        byte[] salt = new byte[ShareValidation.SALT_BYTES];
        random.nextBytes(salt);
        byte[] payloadId = new byte[ShareValidation.PAYLOAD_ID_BYTES];
        random.nextBytes(payloadId);
        byte[] wrapIv = new byte[ShareValidation.IV_BYTES];
        random.nextBytes(wrapIv);
        byte[] payloadIv = new byte[ShareValidation.IV_BYTES];
        random.nextBytes(payloadIv);
        byte[] dek = new byte[ShareValidation.DEK_BYTES];
        random.nextBytes(dek);

        boolean generated = password == null || password.length == 0;
        char[] effective = generated ? generatePassword() : password;
        try {
            int iterations = ShareValidation.DEFAULT_ITERATIONS;
            String saltB64 = b64u(salt);
            String payloadIdB64 = b64u(payloadId);

            byte[] kek = deriveKey(effective, salt, iterations);
            try {
                String wrappedKey = b64u(gcmEncrypt(dek, kek,
                        wrapAad(payloadIdB64, iterations, saltB64).getBytes(StandardCharsets.UTF_8),
                        wrapIv));
                String ciphertext = b64u(gcmEncrypt(
                        plaintext.getBytes(StandardCharsets.UTF_8), dek,
                        payloadAad(payloadIdB64).getBytes(StandardCharsets.UTF_8), payloadIv));

                // 自检（设计 §4.3）：解不开就 500，绝不返回用户永远打不开的包。
                byte[] unwrapped = unwrapQuietly(wrappedKey, kek,
                        wrapAad(payloadIdB64, iterations, saltB64).getBytes(StandardCharsets.UTF_8),
                        wrapIv);
                if (unwrapped == null || !Arrays.equals(unwrapped, dek)) {
                    throw new IllegalStateException("share self-check failed");
                }

                var envelope = ShareEnvelope.toJsonNode(mapper(), payloadIdB64, iterations,
                        saltB64, b64u(wrapIv), wrappedKey, b64u(payloadIv), ciphertext);
                return new Encrypted(envelope, effective.clone(), generated);
            } finally {
                Arrays.fill(kek, (byte) 0);
            }
        } catch (ShareValidation.ShareException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("分享加密失败", e);
        } finally {
            if (generated) Arrays.fill(effective, '\0');
            Arrays.fill(dek, (byte) 0);
        }
    }

    // ==================== 解密 ====================

    /**
     * 解析分享文本为已校验形状的信封。只做形状与 KDF 参数检查，不解密。
     * 口令错误、GCM 失败的合并语义在 {@link #decrypt(Envelope, char[])}。
     */
    public ShareEnvelope.Envelope parseEnvelope(String shareText) {
        ShareValidation.checkShareText(shareText);
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = mapper().readTree(shareText);
        } catch (Exception e) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_MALFORMED, "分享文件格式不正确");
        }
        return ShareEnvelope.parse(root);
    }

    /**
     * 带口令的解密入口。候选顺序：原样 → 去掉分组连字符 → 去掉全部连字符。
     * 用户复制界面上的 {@code XXXXX-XXXXX-...} 直接粘贴时不应解不开；
     * 自定义口令里的连字符属于口令本身，原样优先，不受影响。
     */
    public String decrypt(ShareEnvelope.Envelope envelope, char[] rawPassword) {
        if (rawPassword == null || rawPassword.length == 0
                || rawPassword.length > ShareValidation.MAX_PASSWORD_CHARS) {
            throw passwordWrong();
        }
        ShareValidation.ShareException firstFailure = null;
        try {
            return decryptNormalized(envelope, rawPassword);
        } catch (ShareValidation.ShareException e) {
            firstFailure = e;
        }
        for (char[] candidate : ShareValidation.passwordCandidates(rawPassword)) {
            try {
                return decryptNormalized(envelope, candidate);
            } catch (ShareValidation.ShareException ignored) {
                // 继续尝试下一个候选；全部失败后抛第一次的错误（文案固定）
            } finally {
                Arrays.fill(candidate, '\0');
            }
        }
        throw firstFailure;
    }

    private String decryptNormalized(ShareEnvelope.Envelope envelope, char[] password) {
        byte[] salt = b64uDecode(envelope.keys.get(0).kdf.salt);
        byte[] wrapIv = b64uDecode(envelope.keys.get(0).wrap.iv);
        byte[] dek;
        byte[] kek = deriveKey(password, salt, envelope.keys.get(0).kdf.iterations);
        try {
            dek = unwrapQuietly(envelope.keys.get(0).wrap.wrappedKey, kek,
                    wrapAad(envelope.payloadId, envelope.keys.get(0).kdf.iterations,
                            envelope.keys.get(0).kdf.salt).getBytes(StandardCharsets.UTF_8), wrapIv);
            if (dek == null || dek.length != ShareValidation.DEK_BYTES) {
                throw passwordWrong();
            }
        } finally {
            Arrays.fill(kek, (byte) 0);
        }
        try {
            byte[] payloadIv = b64uDecode(envelope.payload.iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dek, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, payloadIv));
            // AAD 必须与加密端逐字节一致，否则 payload 永远不会通过 tag 校验
            cipher.updateAAD(payloadAad(envelope.payloadId).getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(b64uDecode(envelope.payload.ciphertext));
            if (plain.length > ShareValidation.MAX_SHARE_TEXT_CHARS) {
                throw new ShareValidation.ShareException(ShareValidation.ERR_SIZE_EXCEEDED,
                        "分享文件超过大小限制");
            }
            return new String(plain, StandardCharsets.UTF_8);
        } catch (ShareValidation.ShareException e) {
            throw e;
        } catch (Exception e) {
            throw passwordWrong();
        } finally {
            Arrays.fill(dek, (byte) 0);
        }
    }

    // ==================== 原语 ====================

    private static ShareValidation.ShareException passwordWrong() {
        return new ShareValidation.ShareException(ShareValidation.ERR_PASSWORD_WRONG,
                "口令错误，或文件已损坏/被篡改");
    }

    private byte[] deriveKey(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("密钥派生失败", e);
        } finally {
            spec.clearPassword();
        }
    }

    private byte[] gcmEncrypt(byte[] plaintext, byte[] key, byte[] aad, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv));
        if (aad != null) cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    /** 解包失败返回 null 而不是抛（用于自检与口令错误合并语义）。 */
    private byte[] unwrapQuietly(String wrappedB64, byte[] kek, byte[] aad, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
            if (aad != null) cipher.updateAAD(aad);
            return cipher.doFinal(b64uDecode(wrappedB64));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 口令生成 ====================

    /** Crockford Base32（去除 I L O U），16 字节熵 → 26 字符。 */
    static char[] generatePassword(SecureRandom random) {
        String alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
        // 每字符 5 bit，26 字符 ≥ 128 bit
        StringBuilder sb = new StringBuilder(26);
        for (int i = 0; i < 26; i++) {
            sb.append(alphabet.charAt(random.nextInt(32)));
        }
        return sb.toString().toCharArray();
    }

    char[] generatePassword() {
        return generatePassword(random);
    }

    /** 分组显示：XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-X */
    public static String formatPassword(char[] password) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < password.length; i++) {
            if (i > 0 && i % 5 == 0) sb.append('-');
            sb.append(password[i]);
        }
        return sb.toString();
    }

    // ==================== 编码 ====================

    static String b64u(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    static byte[] b64uDecode(String value) {
        return Base64.getUrlDecoder().decode(value);
    }

    private static com.fasterxml.jackson.databind.ObjectMapper mapper() {
        return new com.fasterxml.jackson.databind.ObjectMapper();
    }

    /** 加密结果：信封 JSON 节点 + 口令。 */
    public record Encrypted(
            com.fasterxml.jackson.databind.node.ObjectNode envelope,
            char[] password,
            boolean passwordGenerated) {
    }
}
