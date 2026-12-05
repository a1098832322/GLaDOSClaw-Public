package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 信封与加解密（设计 §12.1）。使用固定随机源，保证可重复。
 */
class ShareCipherTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 固定种子随机源：可重复，且不需要真实熵。 */
    private static SecureRandom fixedRandom(long seed) {
        try {
            SecureRandom random = SecureRandom.getInstance("SHA1PRNG");
            random.setSeed(seed);
            return random;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ShareCipher cipher() {
        return new ShareCipher(fixedRandom(42));
    }

    private String samplePayload() {
        return "{\"schema\":1,\"includesSecrets\":true,"
                + "\"providers\":[{\"name\":\"openai\",\"apiBase\":\"https://api.openai.com/v1\","
                + "\"apiKey\":\"sk-test-123\"}],"
                + "\"models\":[{\"id\":\"gpt-5\",\"provider\":\"openai\",\"model\":\"gpt-5\"}]}";
    }

    private String envelopeJson(ShareCipher cipher, String plaintext, String password) {
        ShareCipher.Encrypted encrypted = cipher.encrypt(plaintext, password.toCharArray());
        return encrypted.envelope().toPrettyString();
    }

    @Test
    void roundTrip() throws Exception {
        ShareCipher cipher = cipher();
        String json = envelopeJson(cipher, samplePayload(), "correct-horse-battery");
        ShareEnvelope.Envelope envelope = cipher.parseEnvelope(json);
        String plain = cipher.decrypt(envelope, "correct-horse-battery".toCharArray());
        assertEquals(samplePayload(), plain);
    }

    @Test
    void wrongPasswordMapsToPasswordWrong() throws Exception {
        ShareCipher cipher = cipher();
        String json = envelopeJson(cipher, samplePayload(), "correct-horse-battery");
        ShareEnvelope.Envelope envelope = cipher.parseEnvelope(json);
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> cipher.decrypt(envelope, "wrong-password-value".toCharArray()));
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, error.code());
    }

    @Test
    void tamperedCiphertextFails() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        String original = root.path("payload").path("ciphertext").asText();
        // 翻转一个字符（保持合法 base64url 字符集）
        char first = original.charAt(0);
        char replacement = first == 'A' ? 'B' : 'A';
        ((ObjectNode) root.get("payload")).put("ciphertext", replacement + original.substring(1));

        ShareEnvelope.Envelope envelope = ShareEnvelope.parse(root);
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> cipher.decrypt(envelope, "correct-horse-battery".toCharArray()));
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, error.code());
    }

    @Test
    void payloadFromAnotherEnvelopeFails() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode a = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        ObjectNode b = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));

        // 把 B 的 payload 段塞进 A（payloadId 不同 → AAD 不匹配）
        a.set("payload", b.get("payload"));
        ShareEnvelope.Envelope envelope = ShareEnvelope.parse(a);
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> cipher.decrypt(envelope, "correct-horse-battery".toCharArray()));
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, error.code());
    }

    @Test
    void tamperedIterationsFails() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        ObjectNode kdf = (ObjectNode) root.path("keys").get(0).get("kdf");
        kdf.put("iterations", 700_000);

        ShareEnvelope.Envelope envelope = ShareEnvelope.parse(root);
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> cipher.decrypt(envelope, "correct-horse-battery".toCharArray()));
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, error.code());
    }

    @Test
    void unsupportedFormatRejected() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        root.put("format", 2);
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> ShareEnvelope.parse(root));
        assertEquals(ShareValidation.ERR_VERSION_UNSUPPORTED, error.code());
    }

    @Test
    void missingFormatRejected() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        root.remove("format");
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> ShareEnvelope.parse(root));
        assertEquals(ShareValidation.ERR_MALFORMED, error.code());
    }

    @Test
    void twoPasswordEntriesRejected() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        JsonNode first = root.get("keys").get(0);
        ((com.fasterxml.jackson.databind.node.ArrayNode) root.get("keys")).add(first.deepCopy());
        ShareValidation.ShareException error = assertThrows(ShareValidation.ShareException.class,
                () -> ShareEnvelope.parse(root));
        assertEquals(ShareValidation.ERR_MALFORMED, error.code());
    }

    @Test
    void iterationsOutOfRangeRejected() throws Exception {
        ShareCipher cipher = cipher();
        ObjectNode root = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        ((ObjectNode) root.path("keys").get(0).get("kdf")).put("iterations", 10_000);
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class, () -> ShareEnvelope.parse(root)).code());

        ObjectNode tooHigh = (ObjectNode) MAPPER.readTree(envelopeJson(cipher, samplePayload(), "correct-horse-battery"));
        ((ObjectNode) tooHigh.path("keys").get(0).get("kdf")).put("iterations", 10_000_000);
        assertEquals(ShareValidation.ERR_INVALID_VALUE, assertThrows(
                ShareValidation.ShareException.class, () -> ShareEnvelope.parse(tooHigh)).code());
    }

    @Test
    void generatedPasswordIsFormattedAndLongEnough() {
        ShareCipher cipher = cipher();
        ShareCipher.Encrypted encrypted = cipher.encrypt(samplePayload(), new char[0]);
        assertTrue(encrypted.passwordGenerated());
        assertEquals(26, encrypted.password().length);
        String formatted = ShareCipher.formatPassword(encrypted.password());
        assertEquals(31, formatted.length()); // 26 字符 + 5 个分隔符
        assertTrue(formatted.matches("[0-9A-Z-]+"));
    }

    private ShareEnvelope.Envelope parse(ShareCipher.Encrypted encrypted) throws Exception {
        return cipher().parseEnvelope(MAPPER.writeValueAsString(encrypted.envelope()));
    }

    @Test
    void groupedPasswordFromUiDecrypts() throws Exception {
        ShareCipher cipher = cipher();
        ShareCipher.Encrypted encrypted = cipher.encrypt(samplePayload(), new char[0]);
        ShareEnvelope.Envelope envelope = parse(encrypted);
        // 用户拿到的就是分组展示值，原样粘贴必须能解开
        String grouped = ShareCipher.formatPassword(encrypted.password());
        assertEquals(samplePayload(), cipher.decrypt(envelope, grouped.toCharArray()));
        // 首尾空白同样容忍
        assertEquals(samplePayload(), cipher.decrypt(envelope, ("  " + grouped + "\n").toCharArray()));
    }

    @Test
    void customPasswordIsUsedVerbatim() throws Exception {
        ShareCipher cipher = cipher();
        // 自定义口令里的连字符属于口令本身，不能被归一化掉
        char[] custom = "correct-horse-battery-staple".toCharArray();
        ShareCipher.Encrypted encrypted = cipher.encrypt(samplePayload(), custom);
        assertFalse(encrypted.passwordGenerated());
        ShareEnvelope.Envelope envelope = parse(encrypted);
        assertEquals(samplePayload(), cipher.decrypt(envelope, custom.clone()));
        String unseparated = "correct-horse-battery-staple".replace("-", "");
        assertEquals(ShareValidation.ERR_PASSWORD_WRONG, assertThrows(
                ShareValidation.ShareException.class,
                () -> cipher.decrypt(envelope, unseparated.toCharArray())).code());
    }

    @Test
    void envelopeHeaderLeaksNoBusinessData() throws Exception {
        ShareCipher cipher = cipher();
        String json = envelopeJson(cipher, samplePayload(), "correct-horse-battery");
        assertFalse(json.contains("openai"));
        assertFalse(json.contains("sk-test-123"));
        assertFalse(json.contains("api.openai.com"));
    }

    @Test
    void samePlaintextDifferentPasswordsProduceDifferentCiphertext() {
        ShareCipher cipher = cipher();
        String a = envelopeJson(cipher, samplePayload(), "correct-horse-battery");
        String b = envelopeJson(cipher, samplePayload(), "correct-horse-battery");
        assertNotEquals(a, b, "每次导出必须有新的 salt/IV/DEK");
    }

    @Test
    void utf8PayloadRoundTrips() throws Exception {
        ShareCipher cipher = cipher();
        String payload = "{\"label\":\"给同事的中文标签 ✅\"}";
        String json = envelopeJson(cipher, payload, "correct-horse-battery");
        ShareEnvelope.Envelope envelope = cipher.parseEnvelope(json);
        assertEquals(payload, cipher.decrypt(envelope, "correct-horse-battery".toCharArray()));
    }

    @Test
    void preparedVectorDecrypts() throws Exception {
        // 跨端向量：由 Java 侧生成，share-decrypt.html 必须解出同一明文
        java.nio.file.Path vectors = java.nio.file.Paths.get(
                "src/test/resources/share/vectors.json");
        if (!java.nio.file.Files.exists(vectors)) {
            return; // 由 VectorFixtureGenerator 首次生成
        }
        JsonNode root = MAPPER.readTree(java.nio.file.Files.readString(vectors, StandardCharsets.UTF_8));
        ShareCipher cipher = new ShareCipher();
        for (JsonNode vector : root.path("vectors")) {
            ShareEnvelope.Envelope envelope = cipher.parseEnvelope(vector.get("envelope").toString());
            assertEquals(vector.get("plaintext").asText(),
                    cipher.decrypt(envelope, vector.get("password").asText().toCharArray()));
        }
    }
}
