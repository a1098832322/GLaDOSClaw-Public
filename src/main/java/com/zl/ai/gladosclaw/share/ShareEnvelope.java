package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * 分享信封（设计 §3.1）。外壳为明文 JSON，业务内容全部在
 * {@code payload.ciphertext} 内；外壳只暴露格式版本与 KDF 参数。
 *
 * <p>反序列化使用宽松映射（调用方先做 magic/format/keys 形状校验），
 * 序列化只输出白名单字段。</p>
 */
public class ShareEnvelope {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Envelope {
        public String magic;
        public Integer format;
        public String payloadId;
        public List<KeyEntry> keys;
        public Payload payload;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class KeyEntry {
        public String type;
        public Kdf kdf;
        public Wrap wrap;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Kdf {
        public String alg;
        public Integer iterations;
        public String salt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Wrap {
        public String alg;
        public String iv;
        public String wrappedKey;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Payload {
        public String alg;
        public String iv;
        public String ciphertext;
    }

    private ShareEnvelope() {
    }

    /** 构建可序列化的信封节点（只含白名单字段）。 */
    public static com.fasterxml.jackson.databind.node.ObjectNode toJsonNode(
            com.fasterxml.jackson.databind.ObjectMapper mapper,
            String payloadIdB64, int iterations, String saltB64,
            String wrapIvB64, String wrappedKeyB64,
            String payloadIvB64, String ciphertextB64) {
        var root = mapper.createObjectNode();
        root.put("magic", ShareValidation.MAGIC);
        root.put("format", ShareValidation.FORMAT_V1);
        root.put("payloadId", payloadIdB64);

        var key = root.putArray("keys").addObject();
        key.put("type", "password");
        var kdf = key.putObject("kdf");
        kdf.put("alg", ShareValidation.KDF_ALG);
        kdf.put("iterations", iterations);
        kdf.put("salt", saltB64);
        var wrap = key.putObject("wrap");
        wrap.put("alg", ShareValidation.CIPHER_ALG);
        wrap.put("iv", wrapIvB64);
        wrap.put("wrappedKey", wrappedKeyB64);

        var payload = root.putObject("payload");
        payload.put("alg", ShareValidation.CIPHER_ALG);
        payload.put("iv", payloadIvB64);
        payload.put("ciphertext", ciphertextB64);
        return root;
    }

    /**
     * 解析并做形状校验（magic/format/keys 恰好 1 个 password 条目、
     * 二进制字段长度精确）。任何不合规抛 {@link ShareValidation.ShareException}。
     */
    public static Envelope parse(com.fasterxml.jackson.databind.JsonNode root) {
        if (root == null || !root.isObject()) {
            throw malformed();
        }
        if (!ShareValidation.MAGIC.equals(root.path("magic").asText(null))) {
            throw malformed();
        }
        JsonNode formatNode = root.get("format");
        if (formatNode == null || !formatNode.isInt()) {
            throw malformed();
        }
        if (formatNode.asInt() != ShareValidation.FORMAT_V1) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_VERSION_UNSUPPORTED,
                    "分享文件版本不受支持，请升级 GLaDOS");
        }
        if (!root.has("payloadId") || !root.get("payloadId").isTextual()
                || decodeB64uLength(root.get("payloadId").asText()) != ShareValidation.PAYLOAD_ID_BYTES) {
            throw malformed();
        }

        JsonNode keys = root.get("keys");
        if (keys == null || !keys.isArray() || keys.size() != 1) {
            throw malformed();
        }
        JsonNode key = keys.get(0);
        if (!"password".equals(key.path("type").asText(null))) {
            throw malformed();
        }

        JsonNode kdf = key.get("kdf");
        if (kdf == null || !kdf.isObject()
                || !ShareValidation.KDF_ALG.equals(kdf.path("alg").asText(null))) {
            throw malformed();
        }
        JsonNode iterationsNode = kdf.get("iterations");
        if (iterationsNode == null || !iterationsNode.isInt()) {
            throw malformed();
        }
        ShareValidation.checkIterations(iterationsNode.asInt());
        if (!kdf.has("salt") || !kdf.get("salt").isTextual()
                || decodeB64uLength(kdf.get("salt").asText()) != ShareValidation.SALT_BYTES) {
            throw malformed();
        }

        JsonNode wrap = key.get("wrap");
        if (wrap == null || !wrap.isObject()
                || !ShareValidation.CIPHER_ALG.equals(wrap.path("alg").asText(null))
                || !wrap.has("iv") || !wrap.get("iv").isTextual()
                || decodeB64uLength(wrap.get("iv").asText()) != ShareValidation.IV_BYTES
                || !wrap.has("wrappedKey") || !wrap.get("wrappedKey").isTextual()) {
            throw malformed();
        }
        if (decodeB64uLength(wrap.get("wrappedKey").asText())
                != ShareValidation.DEK_BYTES + 16) {
            throw malformed();
        }

        JsonNode payload = root.get("payload");
        if (payload == null || !payload.isObject()
                || !ShareValidation.CIPHER_ALG.equals(payload.path("alg").asText(null))
                || !payload.has("iv") || !payload.get("iv").isTextual()
                || decodeB64uLength(payload.get("iv").asText()) != ShareValidation.IV_BYTES
                || !payload.has("ciphertext") || !payload.get("ciphertext").isTextual()) {
            throw malformed();
        }

        Envelope envelope = new Envelope();
        envelope.magic = ShareValidation.MAGIC;
        envelope.format = ShareValidation.FORMAT_V1;
        envelope.payloadId = root.get("payloadId").asText();
        KeyEntry entry = new KeyEntry();
        entry.type = "password";
        Kdf kdfPojo = new Kdf();
        kdfPojo.alg = ShareValidation.KDF_ALG;
        kdfPojo.iterations = iterationsNode.asInt();
        kdfPojo.salt = kdf.get("salt").asText();
        entry.kdf = kdfPojo;
        Wrap wrapPojo = new Wrap();
        wrapPojo.alg = ShareValidation.CIPHER_ALG;
        wrapPojo.iv = wrap.get("iv").asText();
        wrapPojo.wrappedKey = wrap.get("wrappedKey").asText();
        entry.wrap = wrapPojo;
        envelope.keys = List.of(entry);
        Payload payloadPojo = new Payload();
        payloadPojo.alg = ShareValidation.CIPHER_ALG;
        payloadPojo.iv = payload.get("iv").asText();
        payloadPojo.ciphertext = payload.get("ciphertext").asText();
        envelope.payload = payloadPojo;
        return envelope;
    }

    private static ShareValidation.ShareException malformed() {
        return new ShareValidation.ShareException(ShareValidation.ERR_MALFORMED, "分享文件格式不正确");
    }

    /** base64url 无填充长度（解码前先看长度，坏输入返回 -1）。 */
    static int decodeB64uLength(String value) {
        if (value == null || value.isEmpty()) return -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return -1;
        }
        return value.length() * 6 / 8;
    }
}
