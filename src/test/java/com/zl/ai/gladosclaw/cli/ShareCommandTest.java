package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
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
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code glados share} 的 CLI 契约（设计 §9）。
 *
 * <p>只覆盖不需要交互终端的分支：口令一律走 {@code --password-stdin}。
 * 重点锁定三条安全约束：</p>
 * <ul>
 *   <li>没有 {@code --password} 参数（避免口令进入 shell history / ps）；</li>
 *   <li>{@code decrypt --out} 必须同时给 {@code --force}，写出的文件权限是 600；</li>
 *   <li>输出里不出现明文 Key，错误口令只给固定文案。</li>
 * </ul>
 */
class ShareCommandTest {

    @TempDir
    Path tempDir;

    private Path configPath;

    @BeforeEach
    void setUp() throws Exception {
        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(tempDir.toString());
        config.setProviders(new ProvidersConfig());
        ProvidersConfig.ProviderConfig provider =
                new ProvidersConfig.ProviderConfig("https://share-cli.example/v1");
        provider.setApiKey("sk-share-cli-secret");
        config.getProviders().addProvider("shared", provider);
        configPath = tempDir.resolve("config.json");
        ConfigLoader.save(configPath.toString(), config);
    }

    private ShareCommand command() {
        ShareCommand command = new ShareCommand();
        command.setConfigPath(configPath.toString());
        return command;
    }

    /** 用给定 stdin 跑一次命令，返回 [exitCode, stdout, stderr]。 */
    private Object[] run(ShareCommand command, String stdin, String... args) throws Exception {
        InputStream originalIn = System.in;
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            int code = command.execute(args);
            return new Object[] {code,
                    out.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8)};
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    private Path exportToFile() throws Exception {
        Path file = tempDir.resolve("share.gladoss");
        Object[] result = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "export", "--provider", "shared", "--password-stdin", "--out", file.toString());
        assertEquals(0, result[0], "export 失败: " + result[2]);
        assertTrue(Files.exists(file));
        return file;
    }

    @Test
    void exportWritesEnvelopeWithoutPlaintextKey() throws Exception {
        Path file = exportToFile();
        String text = Files.readString(file);

        assertTrue(text.contains("GLADOS-SHARE"));
        assertFalse(text.contains("sk-share-cli-secret"), "分享文件里不能出现明文 Key");
        // 自定义口令不打印生成提示
        Object[] again = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "export", "--provider", "shared", "--password-stdin", "--stdout");
        assertEquals(0, again[0]);
        assertTrue(((String) again[1]).contains("GLADOS-SHARE"));
    }

    @Test
    void inspectShowsMaskedKeyOnly() throws Exception {
        Path file = exportToFile();
        Object[] result = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "inspect", file.toString(), "--password-stdin");

        assertEquals(0, result[0], String.valueOf(result[2]));
        String out = (String) result[1];
        assertTrue(out.contains("shared"));
        assertTrue(out.contains("****"));
        assertFalse(out.contains("sk-share-cli-secret"));
    }

    @Test
    void wrongPasswordFailsWithFixedMessage() throws Exception {
        Path file = exportToFile();
        Object[] result = run(command(), "wrong-password-0000\n",
                "inspect", file.toString(), "--password-stdin");

        assertEquals(2, result[0]);
        assertTrue(((String) result[2]).contains("SHARE_PASSWORD_WRONG"));
        assertTrue(((String) result[2]).contains("口令错误，或文件已损坏/被篡改"));
    }

    @Test
    void decryptWithoutForceRefusesToWritePlaintext() throws Exception {
        Path file = exportToFile();
        Path plain = tempDir.resolve("plain.json");

        Object[] result = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "decrypt", file.toString(), "--password-stdin", "--out", plain.toString());

        assertEquals(1, result[0]);
        assertTrue(((String) result[2]).contains("--force"));
        assertFalse(Files.exists(plain));
    }

    @Test
    void decryptWithForceWritesOwnerOnlyFile() throws Exception {
        Path file = exportToFile();
        Path plain = tempDir.resolve("plain.json");

        Object[] result = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "decrypt", file.toString(), "--password-stdin",
                "--out", plain.toString(), "--force");

        assertEquals(0, result[0], String.valueOf(result[2]));
        String json = Files.readString(plain);
        assertTrue(json.contains("sk-share-cli-secret"), "明文导出应保留 Key");
        // 摘要（stdout）不得泄漏明文
        assertFalse(((String) result[1]).contains("sk-share-cli-secret"));

        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(plain);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    permissions, "明文文件必须是 600");
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统（Windows）：跳过权限断言
        }
    }

    @Test
    void dryRunDoesNotTouchConfig() throws Exception {
        Path file = exportToFile();
        String before = Files.readString(configPath);

        Object[] result = run(command(), "K7M4PQ9RT2VW5XZ8\n",
                "import", file.toString(), "--password-stdin", "--dry-run");

        assertEquals(0, result[0], String.valueOf(result[2]));
        assertTrue(((String) result[1]).contains("dry-run"));
        assertEquals(before, Files.readString(configPath));
    }

    @Test
    void passwordFlagIsNotAccepted() throws Exception {
        // --password 会被当成未知选项而不是口令：绝不能让口令从 argv 进入
        Path file = exportToFile();
        Object[] result = run(command(), "",
                "decrypt", file.toString(), "--password", "K7M4PQ9RT2VW5XZ8");

        // 没有 TTY 也没有 --password-stdin → 明确提示改用管道，且不会把 argv 当口令
        assertNotEquals(0, result[0]);
        assertTrue(((String) result[2]).contains("--password-stdin"));
    }
}
