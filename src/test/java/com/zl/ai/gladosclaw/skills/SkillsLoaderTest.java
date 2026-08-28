package com.zl.ai.gladosclaw.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
