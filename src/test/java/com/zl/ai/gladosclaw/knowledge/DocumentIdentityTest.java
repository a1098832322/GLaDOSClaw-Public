package com.zl.ai.gladosclaw.knowledge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link DocumentIdentity} 单测：相对路径规范化、文档标识的稳定性与区分度，
 * 以及分段标识与旧公式的兼容性。
 */
@DisplayName("DocumentIdentity 测试")
class DocumentIdentityTest {

    // ==================== normalizeRelativePath ====================

    @Test
    @DisplayName("规范化：反斜杠统一、空段与 . 段丢弃")
    void normalize_UnifiesSeparatorsAndDropsNoise() {
        assertEquals("A/B/c/d", DocumentIdentity.normalizeRelativePath("A\\B//c/./d"));
    }

    @Test
    @DisplayName("规范化：开头斜杠被剥离（浏览器目录选择器常返回 /a/b）")
    void normalize_StripsLeadingSlash() {
        assertEquals("a/b.md", DocumentIdentity.normalizeRelativePath("/a/b.md"));
    }

    @Test
    @DisplayName("规范化：非法输入一律 IllegalArgumentException")
    void normalize_RejectsIllegalInputs() {
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath(null));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("   "));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("/"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("a/../b"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath(".."));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("a/\u0000b"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("a/\u0007b"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("C:/tmp/a.md"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.normalizeRelativePath("a".repeat(513)));
    }

    // ==================== documentId ====================

    @Test
    @DisplayName("documentId：同一入参多次调用结果稳定，且以 doc_ 开头")
    void documentId_IsStable() {
        String first = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");
        String second = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");

        assertEquals(first, second);
        assertTrue(first.startsWith("doc_"));
        assertEquals(4 + 24, first.length());
    }

    @Test
    @DisplayName("documentId：内容相同但路径不同 → 不同标识（身份锚定在路径而非正文）")
    void documentId_DiffersByPath() {
        assertNotEquals(DocumentIdentity.documentId("kb1", "sc_1", "a/b.md"),
                DocumentIdentity.documentId("kb1", "sc_1", "a/c.md"));
    }

    @Test
    @DisplayName("documentId：scopeId 不同 → 不同标识")
    void documentId_DiffersByScope() {
        assertNotEquals(DocumentIdentity.documentId("kb1", "sc_1", "a/b.md"),
                DocumentIdentity.documentId("kb1", "sc_2", "a/b.md"));
    }

    @Test
    @DisplayName("documentId：kbId 不同 → 不同标识")
    void documentId_DiffersByKb() {
        assertNotEquals(DocumentIdentity.documentId("kb1", "sc_1", "a/b.md"),
                DocumentIdentity.documentId("kb2", "sc_1", "a/b.md"));
    }

    @Test
    @DisplayName("documentId：空入参拒绝")
    void documentId_RejectsBlankInputs() {
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.documentId(null, "sc_1", "a.md"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.documentId("kb1", " ", "a.md"));
        assertThrows(IllegalArgumentException.class, () -> DocumentIdentity.documentId("kb1", "sc_1", null));
    }

    // ==================== contentHash ====================

    @Test
    @DisplayName("contentHash：完整 64 位 sha256，null 视同空串")
    void contentHash_IsFullSha256() throws Exception {
        assertEquals(sha256Hex("abc"), DocumentIdentity.contentHash("abc"));
        assertEquals(64, DocumentIdentity.contentHash("abc").length());
        assertEquals(DocumentIdentity.contentHash(""), DocumentIdentity.contentHash(null));
    }

    // ==================== chunkId / legacyChunkId ====================

    @Test
    @DisplayName("legacyChunkId：与旧公式（KnowledgeBaseService.chunkDocId）逐位一致")
    void legacyChunkId_MatchesOldFormula() throws Exception {
        String expected = sha256Hex("标题#3#正文内容").substring(0, 32);
        assertEquals(expected, DocumentIdentity.legacyChunkId("标题", 3, "正文内容"));
        assertEquals(sha256Hex("#0#").substring(0, 32), DocumentIdentity.legacyChunkId(null, 0, ""));
    }

    @Test
    @DisplayName("chunkId：同一 documentId 下稳定")
    void chunkId_IsStable() {
        String documentId = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");
        assertEquals(DocumentIdentity.chunkId(documentId, 0, "同一段正文"),
                DocumentIdentity.chunkId(documentId, 0, "同一段正文"));
    }

    @Test
    @DisplayName("chunkId：标题/序号/正文全相同但 documentId 不同 → 不同分段标识")
    void chunkId_DiffersByDocumentId() {
        String docA = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");
        String docB = DocumentIdentity.documentId("kb1", "sc_1", "a/c.md");

        assertNotEquals(DocumentIdentity.chunkId(docA, 0, "同一段正文"),
                DocumentIdentity.chunkId(docB, 0, "同一段正文"));
    }

    @Test
    @DisplayName("chunkId：长度 32，且与 legacyChunkId 使用不同公式")
    void chunkId_HasExpectedShape() {
        String documentId = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");
        String chunkId = DocumentIdentity.chunkId(documentId, 1, "正文");

        assertEquals(32, chunkId.length());
        assertNotEquals(DocumentIdentity.legacyChunkId("标题", 1, "正文"), chunkId);
    }

    // ==================== sourceKey ====================

    @Test
    @DisplayName("sourceKey：doc: 前缀 + documentId")
    void sourceKey_HasDocPrefix() {
        String documentId = DocumentIdentity.documentId("kb1", "sc_1", "a/b.md");
        assertEquals("doc:" + documentId, DocumentIdentity.sourceKey(documentId));
    }

    /** 独立复算旧公式，避免测试与实现共用同一段代码而互相"证明"正确。 */
    private static String sha256Hex(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }
}
