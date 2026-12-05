package com.zl.ai.gladosclaw.knowledge;

import com.zl.ai.gladosclaw.knowledge.adapter.NamingRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PhysicalNamePolicy} 单测：可读段的抽取/别名优先/截断与退回系统标识，
 * 以及非法别名与非法物理名的拒绝路径。
 */
@DisplayName("PhysicalNamePolicy 测试")
class PhysicalNamePolicyTest {

    private static final Pattern CHARSET = Pattern.compile("^[A-Za-z0-9_]+$");

    @Test
    @DisplayName("英文 kbId：从 kbId 抽出的可读段插入物理名，哈希后缀与 hex8 一致")
    void englishKbId_YieldsReadableName() {
        String kbId = "work_notes";
        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("", kbId, null, NamingRule.lenient());

        String hex8 = KnowledgeBaseCatalog.hex8(kbId);
        assertEquals("kb_work_notes_" + hex8, resolved.physicalName());
        assertEquals(hex8, resolved.systemName().substring("kb_".length()));
        assertTrue(resolved.readable());
        assertEquals("work_notes", resolved.readableSlug());
        assertTrue(resolved.warnings().isEmpty(), "可读名不应产生告警: " + resolved.warnings());
    }

    @Test
    @DisplayName("纯中文 kbId：无可读段，退回 kb_<hex8> 并给出告警")
    void chineseOnlyKbId_FallsBackToSystemName() {
        String kbId = "中文知识库名称";
        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("", kbId, null, NamingRule.lenient());

        assertEquals("kb_" + KnowledgeBaseCatalog.hex8(kbId), resolved.physicalName());
        assertFalse(resolved.readable());
        assertNull(resolved.readableSlug());
        assertEquals(1, resolved.warnings().size(), "readable==null 时应有且仅有一条固定告警");
        assertTrue(resolved.warnings().get(0).contains("库名不含可读的英文/数字部分"));
    }

    @Test
    @DisplayName("中英混合 kbId：可读段只保留 ASCII 字母数字，其余字符折叠为单个下划线")
    void mixedKbId_SlugKeepsAsciiPartsOnly() {
        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("", "KB-中文 2026", null, NamingRule.lenient());

        assertEquals("kb_kb_2026_" + KnowledgeBaseCatalog.hex8("KB-中文 2026"), resolved.physicalName());
        assertEquals("kb_2026", resolved.readableSlug());
        assertTrue(resolved.readable());
    }

    @Test
    @DisplayName("别名优先于 kbId 抽取，且统一小写")
    void aliasTakesPrecedenceOverSlug() {
        String kbId = "work_notes";
        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("", kbId, "my_alias", NamingRule.lenient());

        assertEquals("kb_my_alias_" + KnowledgeBaseCatalog.hex8(kbId), resolved.physicalName());
        assertEquals("my_alias", resolved.readableSlug());
        assertEquals("my_alias", resolved.alias());
        assertTrue(resolved.readable());
    }

    @Test
    @DisplayName("validateAlias：合法别名返回 null，含空格/斜杠/..或超长的别名返回中文错误")
    void validateAlias_RejectsUnsafeAliases() {
        assertNull(PhysicalNamePolicy.validateAlias(null));
        assertNull(PhysicalNamePolicy.validateAlias("   "));
        assertNull(PhysicalNamePolicy.validateAlias("my_alias"));
        assertNull(PhysicalNamePolicy.validateAlias("My-Alias_2026"));

        assertNotNull(PhysicalNamePolicy.validateAlias("Bad Alias"));
        assertNotNull(PhysicalNamePolicy.validateAlias("a/b"));
        assertNotNull(PhysicalNamePolicy.validateAlias("a\\b"));
        assertNotNull(PhysicalNamePolicy.validateAlias(".."));
        assertNotNull(PhysicalNamePolicy.validateAlias("别名"));
        assertNotNull(PhysicalNamePolicy.validateAlias("a".repeat(65)));
    }

    @Test
    @DisplayName("非法别名在 resolve 中直接拒绝")
    void resolve_RejectsInvalidAlias() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PhysicalNamePolicy.resolve("", "kb1", "a/b", NamingRule.lenient()));
        assertTrue(error.getMessage().contains("别名只能包含英文字母、数字、下划线或连字符"));
    }

    @Test
    @DisplayName("空 kbId 直接拒绝")
    void resolve_RejectsBlankKbId() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PhysicalNamePolicy.resolve("", "  ", null, NamingRule.lenient()));
        assertEquals("知识库名称不能为空", error.getMessage());
    }

    @Test
    @DisplayName("前缀参与物理名且保留在前")
    void prefixIsPrepended() {
        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("glados_", "work_notes", null, NamingRule.lenient());

        assertTrue(resolved.physicalName().startsWith("glados_"), resolved.physicalName());
        assertEquals("glados_kb_work_notes_" + KnowledgeBaseCatalog.hex8("work_notes"), resolved.physicalName());
    }

    @Test
    @DisplayName("长前缀+长别名触发截断：结果仍满足字符集且不超上限")
    void longAliasWithPrefix_TruncatesReadableSegment() {
        NamingRule naming = NamingRule.of(CHARSET, 32, false);
        String alias = "abcdefghijklmnopqrstuvwxyz0123456789";

        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("glados_", "work_notes", alias, naming);

        assertTrue(resolved.physicalName().length() <= naming.maxLength(),
                "截断后长度应满足上限: " + resolved.physicalName());
        assertTrue(naming.matchesCharset(resolved.physicalName()), resolved.physicalName());
        assertTrue(resolved.readable(), "截断后仍应保留可读段");
        assertEquals("abcdefghijklm", resolved.readableSlug());
        assertTrue(resolved.warnings().contains("别名/可读段过长，已截断"));
    }

    @Test
    @DisplayName("上限过小时退回系统标识，结果依然合法")
    void tinyMaxLength_FallsBackToSystemNameAndStaysValid() {
        NamingRule naming = NamingRule.of(CHARSET, 15, false);

        PhysicalNamePolicy.ResolvedName resolved =
                PhysicalNamePolicy.resolve("", "work_notes", null, naming);

        assertFalse(resolved.readable(), "留给可读段的空间不足时应退回系统标识");
        assertEquals("kb_" + KnowledgeBaseCatalog.hex8("work_notes"), resolved.physicalName());
        assertTrue(resolved.physicalName().length() <= naming.maxLength());
        assertTrue(naming.matchesCharset(resolved.physicalName()));
        assertTrue(resolved.warnings().contains(
                "库名不含可读的英文/数字部分，将使用系统标识作为物理集合名；可填写英文/数字别名使其可读。"));
    }

    @Test
    @DisplayName("最终物理名仍不合法（前缀本身含非法字符）时抛异常")
    void invalidFinalName_Throws() {
        NamingRule naming = NamingRule.of(CHARSET, 255, false);
        assertThrows(IllegalArgumentException.class,
                () -> PhysicalNamePolicy.resolve("bad-prefix-", "kb1", null, naming));
    }
}
