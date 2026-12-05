package com.zl.ai.gladosclaw.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillsLoaderTest {

    @Test
    void rejectsTraversalNamesAtStorageBoundary(@TempDir Path workspace) throws Exception {
        Path outside = workspace.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("SKILL.md"), "secret");
        SkillsLoader loader = new SkillsLoader(workspace.toString(), null, null);

        assertNull(loader.loadSkill("../outside"));
        assertFalse(loader.saveWorkspaceSkill("../outside", "malicious"));
        assertFalse(loader.deleteWorkspaceSkill("../outside"));
        assertEquals("secret", Files.readString(outside.resolve("SKILL.md")));
    }

    @Test
    void parsesMultilineDescriptionFromFrontmatter(@TempDir Path workspace) throws Exception {
        Path skillDir = workspace.resolve("skills/demo");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: demo
                description: |
                  第一行摘要
                  第二行摘要
                version: 1.0.0
                ---
                # Demo
                """);

        SkillInfo skill = new SkillsLoader(workspace.toString(), null, null)
                .listSkills().stream()
                .filter(item -> item.getName().equals("demo"))
                .findFirst()
                .orElseThrow();

        assertEquals("第一行摘要\n第二行摘要", skill.getDescription());
    }

    @Test
    void foldsMultilineDescriptionWithYamlFoldStyle(@TempDir Path workspace) throws Exception {
        Path skillDir = workspace.resolve("skills/demo");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: demo
                description: >
                  第一段摘要
                  第二段摘要
                ---
                # Demo
                """);

        SkillInfo skill = new SkillsLoader(workspace.toString(), null, null)
                .listSkills().stream()
                .filter(item -> item.getName().equals("demo"))
                .findFirst()
                .orElseThrow();

        assertEquals("第一段摘要 第二段摘要", skill.getDescription());
    }

    @Test
    void loadsSkillsFromGlobalDirectory(@TempDir Path workspace, @TempDir Path global) throws Exception {
        Path skillDir = global.resolve("answer-me-with-html");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: answer-me-with-html
                description: HTML 回答技能
                ---
                # Answer me with HTML
                """);

        SkillInfo skill = new SkillsLoader(workspace.toString(), global.toString(), null)
                .listSkills().stream()
                .filter(item -> item.getName().equals("answer-me-with-html"))
                .findFirst()
                .orElseThrow();

        assertEquals("global", skill.getSource());
        assertEquals("HTML 回答技能", skill.getDescription());
    }

    @Test
    void workspaceSkillOverridesGlobalSkillOfSameName(@TempDir Path workspace, @TempDir Path global) throws Exception {
        Path globalSkillDir = global.resolve("demo");
        Files.createDirectories(globalSkillDir);
        Files.writeString(globalSkillDir.resolve("SKILL.md"), """
                ---
                name: demo
                description: global version
                ---
                # Global Demo
                """);

        Path workspaceSkillDir = workspace.resolve("skills/demo");
        Files.createDirectories(workspaceSkillDir);
        Files.writeString(workspaceSkillDir.resolve("SKILL.md"), """
                ---
                name: demo
                description: workspace version
                ---
                # Workspace Demo
                """);

        SkillsLoader loader = new SkillsLoader(workspace.toString(), global.toString(), null);
        List<SkillInfo> demos = loader.listSkills().stream()
                .filter(item -> item.getName().equals("demo"))
                .toList();

        assertEquals(1, demos.size());
        assertEquals("workspace", demos.get(0).getSource());
        assertEquals("workspace version", demos.get(0).getDescription());
        assertTrue(loader.loadSkill("demo").contains("Workspace Demo"));
    }

    @Test
    void silentlySkipsMissingGlobalDirectory(@TempDir Path workspace) {
        Path missingGlobal = workspace.resolve("does-not-exist");
        SkillsLoader loader = new SkillsLoader(workspace.toString(), missingGlobal.toString(), null);

        // 目录不存在时不得抛异常，仅回退到 workspace + builtin
        assertFalse(loader.listSkills().stream()
                .anyMatch(item -> "global".equals(item.getSource())));
    }

    @Test
    void rejectsTraversalNamesInGlobalDirectory(@TempDir Path workspace, @TempDir Path global) throws Exception {
        Path outside = global.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("SKILL.md"), "secret");
        SkillsLoader loader = new SkillsLoader(workspace.toString(), global.toString(), null);

        assertNull(loader.loadSkill("../outside"));
        assertEquals("secret", Files.readString(outside.resolve("SKILL.md")));
    }

    @Test
    void resolvesDefaultOpenClawGlobalSkillsDir() {
        assertEquals(
                Paths.get(System.getProperty("user.home"), ".openclaw", "skills").toString(),
                SkillsLoader.defaultOpenClawGlobalSkillsDir());
    }
}
