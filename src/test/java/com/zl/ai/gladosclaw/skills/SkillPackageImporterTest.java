package com.zl.ai.gladosclaw.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SkillPackageImporterTest {

    private final SkillPackageImporter importer = new SkillPackageImporter();

    @TempDir Path temp;

    @Test void singleSkillFolderUsesFrontmatterName() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of(
                "weekly-report/SKILL.md", skillMd("周报生成", "把本周记录整理成周报"),
                "weekly-report/references/template.md", "# 模板"));

        SkillPackageImporter.Result result = importer.install(zip, "weekly-report.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(1, result.installed().size());
        assertEquals("周报生成", result.installed().get(0).name());
        assertTrue(Files.exists(root.resolve("周报生成/SKILL.md")));
        assertTrue(Files.exists(root.resolve("周报生成/references/template.md")));
        assertEquals(2, result.installed().get(0).files());
        // 能被现有加载器识别：这是"导入后可用"的判定标准
        assertTrue(loader().listSkills().stream().anyMatch(s -> "周报生成".equals(s.getName())));
    }

    @Test void wrappedRepositoryFolderIsUnwrapped() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of("repo-main/skills/code-review/SKILL.md", skillMd("code-review", "审查代码")));

        SkillPackageImporter.Result result = importer.install(zip, "repo.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(List.of("code-review"), names(result));
        assertTrue(Files.exists(root.resolve("code-review/SKILL.md")));
        assertFalse(Files.exists(root.resolve("repo-main")));
    }

    @Test void multipleSkillsInOnePackageAreInstalledSeparately() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of(
                "bundle/alpha/SKILL.md", skillMd("alpha", "一"),
                "bundle/beta/SKILL.md", skillMd("beta", "二")));

        SkillPackageImporter.Result result = importer.install(zip, "bundle.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(List.of("alpha", "beta"), names(result));
        assertTrue(Files.exists(root.resolve("alpha/SKILL.md")));
        assertTrue(Files.exists(root.resolve("beta/SKILL.md")));
    }

    @Test void rootLevelSkillMdFallsBackToArchiveName() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of("SKILL.md", "---\ndescription: 无名称\n---\n\n# 技能\n"));

        SkillPackageImporter.Result result = importer.install(zip, "My Skill.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(List.of("My-Skill"), names(result));
        assertTrue(Files.exists(root.resolve("My-Skill/SKILL.md")));
    }

    @Test void invalidFolderNameIsNormalizedIntoAccessibleIdentifier() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of("My Skill v1.2/SKILL.md", skillMd("", "带非法字符的目录名")));

        SkillPackageImporter.Result result = importer.install(zip, "x.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(List.of("My-Skill-v1-2"), names(result));
        // 名称必须能通过 URL 标识符校验，否则列表可见但点不开
        assertTrue(com.zl.ai.gladosclaw.web.WebUtils.isValidIdentifier(result.installed().get(0).name()));
    }

    @Test void lowercaseSkillFileIsRenamedSoLoaderRecognizesIt() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of("lower/Skill.md", skillMd("lower", "大小写不规范")));

        importer.install(zip, "lower.zip", root, SkillPackageImporter.Policy.RENAME);

        assertTrue(Files.exists(root.resolve("lower/SKILL.md")), "必须修正为 SKILL.md");
        assertTrue(loader().listSkills().stream().anyMatch(s -> "lower".equals(s.getName())));
    }

    @Test void macosJunkIsIgnored() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of(
                "__MACOSX/._secret/SKILL.md", "junk",
                "real/SKILL.md", skillMd("real", "真实技能"),
                "real/.DS_Store", "junk"));

        SkillPackageImporter.Result result = importer.install(zip, "mac.zip", root, SkillPackageImporter.Policy.RENAME);

        assertEquals(List.of("real"), names(result));
        assertFalse(Files.exists(root.resolve("real/.DS_Store")));
        assertFalse(Files.exists(root.resolve("__MACOSX")));
    }

    @Test void missingSkillMdExplainsExpectedStructure() throws Exception {
        byte[] zip = zip(Map.of("docs/readme.md", "# 没有技能"));
        IOException error = assertThrows(IOException.class,
                () -> importer.install(zip, "docs.zip", skillsRoot(), SkillPackageImporter.Policy.RENAME));
        assertTrue(error.getMessage().contains("SKILL.md"), error.getMessage());
    }

    @Test void conflictPoliciesBehaveAsChosen() throws Exception {
        Path root = skillsRoot();
        Files.createDirectories(root.resolve("weekly-report"));
        Files.writeString(root.resolve("weekly-report/SKILL.md"), skillMd("weekly-report", "旧版本"));
        byte[] zip = zip(Map.of("weekly-report/SKILL.md", skillMd("weekly-report", "新版本")));

        // rename：保留旧技能，新技能加后缀
        SkillPackageImporter.Result renamed = importer.install(zip, "a.zip", root, SkillPackageImporter.Policy.RENAME);
        assertEquals(List.of("weekly-report-2"), names(renamed));
        assertTrue(Files.readString(root.resolve("weekly-report/SKILL.md")).contains("旧版本"));

        // skip：什么都不做
        SkillPackageImporter.Result skipped = importer.install(zip, "a.zip", root, SkillPackageImporter.Policy.SKIP);
        assertTrue(skipped.installed().isEmpty());
        assertEquals(List.of("weekly-report"), skipped.skipped());

        // overwrite：替换内容，且不留下临时目录
        SkillPackageImporter.Result replaced = importer.install(zip, "a.zip", root, SkillPackageImporter.Policy.OVERWRITE);
        assertEquals(List.of("weekly-report"), names(replaced));
        assertTrue(replaced.installed().get(0).replaced());
        assertTrue(Files.readString(root.resolve("weekly-report/SKILL.md")).contains("新版本"));
        try (var children = Files.list(root)) {
            assertTrue(children.noneMatch(path -> path.getFileName().toString().startsWith(".skill-import-")));
        }
    }

    @Test void zipSlipIsRejected() throws Exception {
        byte[] zip = zip(Map.of("../evil/SKILL.md", skillMd("evil", "越界")));
        IOException error = assertThrows(IOException.class,
                () -> importer.install(zip, "evil.zip", skillsRoot(), SkillPackageImporter.Policy.RENAME));
        assertTrue(error.getMessage().contains("非法路径"), error.getMessage());
        assertFalse(Files.exists(temp.resolve("workspace/evil")));
    }

    @Test void previewReportsConflictWithoutWriting() throws Exception {
        Path root = skillsRoot();
        Files.createDirectories(root.resolve("alpha"));
        Files.writeString(root.resolve("alpha/SKILL.md"), skillMd("alpha", "已存在"));
        byte[] zip = zip(Map.of(
                "alpha/SKILL.md", skillMd("alpha", "新的"),
                "beta/SKILL.md", skillMd("beta", "新的")));

        SkillPackageImporter.Preview preview = importer.preview(zip, "bundle.zip", root);

        assertEquals(2, preview.skills().size());
        assertTrue(preview.skills().get(0).conflict());
        assertFalse(preview.skills().get(1).conflict());
        assertEquals("新的", preview.skills().get(1).description());
        assertFalse(Files.exists(root.resolve("beta")), "预检不得写入技能目录");
    }

    @Test void packageInternalDuplicateNamesAreRenamed() throws Exception {
        Path root = skillsRoot();
        byte[] zip = zip(Map.of(
                "one/SKILL.md", skillMd("dup", "同名一"),
                "two/SKILL.md", skillMd("dup", "同名二")));

        SkillPackageImporter.Preview preview = importer.preview(zip, "dup.zip", root);
        assertEquals("dup-2", preview.skills().get(1).name());
        assertTrue(preview.skills().get(1).note().contains("重名"));

        SkillPackageImporter.Result result = importer.install(zip, "dup.zip", root, SkillPackageImporter.Policy.RENAME);
        assertEquals(List.of("dup", "dup-2"), names(result));

        // 覆盖策略下，包内第二个同名技能不能把本次刚导入的第一个覆盖掉
        SkillPackageImporter.Result overwritten = importer.install(zip, "dup.zip", root, SkillPackageImporter.Policy.OVERWRITE);
        assertEquals(List.of("dup", "dup-3"), names(overwritten));
        assertTrue(Files.readString(root.resolve("dup/SKILL.md")).contains("同名一"));
        assertTrue(Files.readString(root.resolve("dup-3/SKILL.md")).contains("同名二"));
    }

    @Test void emptyArchiveIsRejected() {
        assertThrows(IOException.class,
                () -> importer.install(new byte[0], "empty.zip", skillsRoot(), SkillPackageImporter.Policy.RENAME));
    }

    // ==================== 辅助 ====================

    private Path skillsRoot() throws IOException {
        Path root = temp.resolve("workspace/skills");
        Files.createDirectories(root);
        return root;
    }

    private SkillsLoader loader() {
        return new SkillsLoader(temp.resolve("workspace").toString(), null, null);
    }

    private static List<String> names(SkillPackageImporter.Result result) {
        return result.installed().stream().map(SkillPackageImporter.Installed::name).toList();
    }

    private static String skillMd(String name, String description) {
        return "---\n" + (name.isBlank() ? "" : "name: " + name + "\n")
                + "description: " + description + "\n---\n\n# 技能\n\n正文\n";
    }

    /** 生成 stored/deflate 均可的最小 zip；保留插入顺序，便于断言顺序稳定。 */
    private static byte[] zip(Map<String, String> entries) throws IOException {
        Map<String, String> ordered = new LinkedHashMap<>(entries);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : ordered.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
