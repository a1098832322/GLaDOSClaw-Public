package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class OnboardDesktopTest {
    @TempDir Path home;
    String previousHome;
    InputStream previousInput;
    PrintStream previousOutput;
    ByteArrayOutputStream output;

    @BeforeEach void isolate() {
        previousHome = System.getProperty("user.home");
        previousInput = System.in;
        previousOutput = System.out;
        System.setProperty("user.home", home.toString());
        output = new ByteArrayOutputStream();
        System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
    }

    @AfterEach void restore() {
        System.setProperty("user.home", previousHome);
        System.setIn(previousInput);
        System.setOut(previousOutput);
    }

    private int initialize(String input) throws Exception {
        System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        return new OnboardCommand().execute(new String[]{"--desktop"});
    }

    @Test void freshHomeCreatesCompleteWorkspaceAndHashedCredentialsWithoutEcho() throws Exception {
        assertEquals(0, initialize("{\"username\":\"初次用户\",\"password\":\"desktop-secret-123\"}"));
        Config config = ConfigLoader.load(ConfigLoader.getConfigPath());
        assertEquals("初次用户", config.getGateway().getUsername());
        assertTrue(config.getGateway().verifyPassword("desktop-secret-123"));
        assertFalse(config.getGateway().verifyPassword("wrong-password"));
        assertFalse(Files.readString(Path.of(ConfigLoader.getConfigPath())).contains("desktop-secret-123"));
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("desktop-secret-123"));
        // 初始化不再自动生成提供商与模型样例：用户需在引导/设置里显式添加
        assertTrue(config.getProviders().getProviderNames().isEmpty());
        assertTrue(config.getModels().getDefinitions().isEmpty());
        assertTrue(config.getAgent().getModel().isBlank());
        Path workspace = home.resolve(".glados/workspace");
        for (String file : new String[]{"AGENTS.md", "SOUL.md", "USER.md", "IDENTITY.md", "PROFILE.md", "memory/MEMORY.md", "memory/HEARTBEAT.md"}) {
            assertTrue(Files.isRegularFile(workspace.resolve(file)), file);
        }
        for (String directory : new String[]{"skills", "sessions", "cron", "topics"}) {
            assertTrue(Files.isDirectory(workspace.resolve(directory)), directory);
        }
    }

    @Test void existingConfigurationIsNeverReplacedOrPromptedFor() throws Exception {
        Path config = home.resolve(".glados/config.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "existing configuration, even if invalid");
        assertThrows(java.io.IOException.class, () -> initialize("{}"));
        assertEquals("existing configuration, even if invalid", Files.readString(config));
        assertFalse(Files.exists(home.resolve(".glados/workspace")));
    }

    @Test void invalidInputDoesNotWriteConfigurationOrExposeSecret() {
        for (String input : new String[]{"{}", "{\"username\":\"admin\",\"password\":\"short\"}", "{\"password\":\"desktop-secret-123\", broken}", "x".repeat(16385)}) {
            Exception error = assertThrows(java.io.IOException.class, () -> initialize(input));
            assertFalse(error.toString().contains("desktop-secret-123"));
            assertNull(error.getCause());
            assertFalse(Files.exists(home.resolve(".glados/config.json")));
        }
    }

    @Test void failedWorkspaceCreationCanBeRetriedAndPreservesExistingTemplates() throws Exception {
        Path workspace = home.resolve(".glados/workspace");
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("USER.md"), "my personal notes");
        Files.writeString(workspace.resolve("skills"), "blocking file");
        String credentials = "{\"username\":\"admin\",\"password\":\"desktop-secret-123\"}";
        assertThrows(java.io.IOException.class, () -> initialize(credentials));
        assertFalse(Files.exists(home.resolve(".glados/config.json")));
        Files.delete(workspace.resolve("skills"));
        assertEquals(0, initialize(credentials));
        assertEquals("my personal notes", Files.readString(workspace.resolve("USER.md")));
    }

    @Test void exclusiveConfigSaveRejectsConfigurationThatAppearsDuringInitialization() throws Exception {
        Path config = home.resolve(".glados/config.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "do not change");
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> ConfigLoader.saveNew(config.toString(), Config.defaultConfig()));
        assertEquals("do not change", Files.readString(config));
    }
}
