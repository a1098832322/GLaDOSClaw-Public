package com.zl.ai.gladosclaw.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 文档/分段标识的确定性计算（§4.6）：同一份文档无论在哪台机器、哪次导入，都应算出同一个
 * {@code documentId}；同一段文本无论重复导入多少次，都应算出同一个 {@code chunkId}。
 *
 * <p>为什么需要它：{@link KnowledgeBaseService} 目前用"标题+序号+正文哈希"做 docId，标题
 * 一改就变成另一篇文档，重复导入会产生重复分段。新方案把"文档身份"锚定在
 * <b>相对路径</b>（跨机器稳定、用户可理解）而不是标题上，标题只作为展示字段。</p>
 *
 * <p>为什么 {@link #legacyChunkId} 还留着：老数据的分段 id 是老公式算出来的，删除/覆盖
 * 老文档时必须还能算出同一个 id 才能命中，不能因为换了公式就删不掉旧分段。</p>
 */
public final class DocumentIdentity {

    /** 形如 {@code C:} 的盘符开头：相对路径不该出现，出现即视为误传的绝对路径。 */
    private static final Pattern DRIVE_LETTER = Pattern.compile("^[A-Za-z]:");

    private static final int MAX_RELATIVE_PATH_LENGTH = 512;

    private DocumentIdentity() {}

    /**
     * 规范化浏览器返回的相对路径：统一分隔符、NFC 归一化、去掉 {@code .} 与空段，
     * 使"同一份文件"在不同浏览器/不同写法下得到同一个字符串。
     *
     * @throws IllegalArgumentException 路径为空、含控制字符、是绝对路径、含 {@code ..} 或过长
     */
    public static String normalizeRelativePath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("相对路径不能为空");
        }
        // 先统一分隔符再归一化：Windows 端返回的反斜杠路径与 POSIX 路径必须收敛到同一个值。
        String value = Normalizer.normalize(raw.replace('\\', '/'), Normalizer.Form.NFC);

        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("相对路径包含控制字符");
            }
        }
        if (DRIVE_LETTER.matcher(value).find()) {
            throw new IllegalArgumentException("相对路径不能是绝对路径");
        }

        while (value.startsWith("/")) {
            value = value.substring(1);
        }

        List<String> segments = new ArrayList<>();
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("相对路径不能包含 ..");
            }
            segments.add(segment);
        }

        String normalized = String.join("/", segments);
        if (normalized.isBlank()) {
            throw new IllegalArgumentException("相对路径不能为空");
        }
        if (normalized.length() > MAX_RELATIVE_PATH_LENGTH) {
            throw new IllegalArgumentException("相对路径过长（上限 512 字符）");
        }
        return normalized;
    }

    /**
     * 文档稳定标识：{@code "doc_" + sha256(kbId \0 scopeId \0 path) 前 24 位}。
     * 用 NUL 做字段分隔符，避免"kbId 尾部和 scopeId 头部拼接"产生碰撞。
     */
    public static String documentId(String kbId, String scopeId, String normalizedPath) {
        if (kbId == null || kbId.isBlank()) {
            throw new IllegalArgumentException("知识库标识不能为空");
        }
        if (scopeId == null || scopeId.isBlank()) {
            throw new IllegalArgumentException("来源范围不能为空");
        }
        if (normalizedPath == null || normalizedPath.isBlank()) {
            throw new IllegalArgumentException("相对路径不能为空");
        }
        return "doc_" + sha256Hex(kbId + "\0" + scopeId + "\0" + normalizedPath).substring(0, 24);
    }

    /** 正文内容哈希（完整 sha256，小写十六进制）；{@code null} 视同空串。 */
    public static String contentHash(String text) {
        return sha256Hex(text == null ? "" : text);
    }

    /**
     * 分段标识：{@code sha256(documentId # index # sha256(chunkText)) 前 32 位}。
     *
     * <p>先把正文哈希再拼进外层摘要，是为了让外层输入长度恒定——正文可以很长，直接拼进去
     * 会让每次哈希的输入规模随分段大小波动。</p>
     */
    public static String chunkId(String documentId, int chunkIndex, String chunkText) {
        String textHash = sha256Hex(chunkText == null ? "" : chunkText);
        return sha256Hex(documentId + "#" + chunkIndex + "#" + textHash).substring(0, 32);
    }

    /**
     * 旧公式的分段标识（与 {@code KnowledgeBaseService.chunkDocId} 完全一致）：
     * {@code sha256(title # index # chunkText) 前 32 位}。仅用于删除/覆盖历史数据。
     */
    public static String legacyChunkId(String title, int chunkIndex, String chunkText) {
        String base = (title == null ? "" : title) + "#" + chunkIndex + "#" + chunkText;
        return sha256Hex(base).substring(0, 32);
    }

    /** 文档来源键：{@code "doc:" + documentId}，与 {@code KnowledgeBaseCatalog.DocumentEntry.sourceKey} 同域。 */
    public static String sourceKey(String documentId) {
        return "doc:" + documentId;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
