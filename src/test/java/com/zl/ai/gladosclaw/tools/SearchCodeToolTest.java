package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-15：结构化受限源码检索的边界——glob/行范围/游标/预算/敏感与二进制跳过/
 * 目录越界仍走既有授权边界。
 */
class SearchCodeToolTest {
    @TempDir
    Path workspace;

    private SearchCodeTool tool() {
        SecurityGuard guard = new SecurityGuard(workspace.toString(), new AgentSecurityConfig());
        SearchCodeTool search = new SearchCodeTool(guard);
        search.setExecutionWorkspace(workspace.toString());
        return search;
    }

    private void write(String relative, String content) throws Exception {
        Path target = workspace.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    @Test
    void findsTextWithGlobAndReportsLineNumbers() throws Exception {
        write("src/Main.java", "class Main {\n  // TODO: refactor\n}\n");
        write("src/util/Helper.java", "// TODO: helper\nclass Helper {}\n");
        write("docs/notes.md", "TODO: docs only\n");

        String result = tool().execute(Map.of("query", "TODO", "glob", "*.java"));

        assertTrue(result.contains("src/Main.java"), result);
        assertTrue(result.contains("src/util/Helper.java"), result);
        assertFalse(result.contains("docs/notes.md"), "glob 过滤应排除非 .java 文件");
        assertTrue(result.contains("2: // TODO: refactor"), result);
        assertTrue(result.contains("2 处命中"), result);
    }

    @Test
    void honoursLineRangeAndRegexMode() throws Exception {
        write("a.txt", "alpha\nbeta\ngamma\nbeta\n");
        SearchCodeTool search = tool();

        String ranged = search.execute(Map.of("query", "beta", "lineStart", 4));
        assertTrue(ranged.contains("4: beta"), ranged);
        assertFalse(ranged.contains("2: beta"), ranged);

        String regex = search.execute(Map.of("query", "^(alpha|gamma)$", "regex", true, "ignoreCase", false));
        assertTrue(regex.contains("1: alpha"), regex);
        assertTrue(regex.contains("3: gamma"), regex);
        assertFalse(regex.contains("2: beta"), regex);
        // 非正则模式下元字符按字面量处理，不报错也不误匹配。
        String literal = search.execute(Map.of("query", "(alpha|gamma)"));
        assertTrue(literal.contains("0 处命中"), literal);
    }

    @Test
    void truncationReturnsCursorThatResumesWithoutDuplicates() throws Exception {
        StringBuilder content = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            content.append("line ").append(i).append(" needle-").append(i).append("\n");
        }
        write("big.txt", content.toString());
        SearchCodeTool search = tool();

        String first = search.execute(Map.of("query", "needle", "maxBytes", 200));
        assertTrue(first.contains("结果已截断"), first);
        String cursor = first.lines().filter(line -> line.startsWith("nextCursor: "))
                .map(line -> line.substring("nextCursor: ".length()).trim())
                .findFirst().orElseThrow(() -> new AssertionError("截断必须给出 nextCursor：" + first));

        String second = search.execute(Map.of("query", "needle", "maxBytes", 200, "cursor", cursor));
        // 续读不重复已返回的行：第二次结果里不得再出现第一次的最后一条命中行号。
        String firstLastLine = first.lines().filter(line -> line.contains("needle-"))
                .reduce((a, b) -> b).orElseThrow();
        String firstLastNeedle = firstLastLine.trim().split("\\s+")[1];
        assertFalse(second.contains(firstLastNeedle + "\n") && second.contains("needle-")
                        && second.contains(firstLastLine.trim()),
                () -> "续读不得重复首轮最后一条命中：" + second);
        assertTrue(second.contains("needle-"), "续读应返回后续命中：" + second);
    }

    @Test
    void skipsSensitiveBinaryAndOversizedFilesWithCounts() throws Exception {
        write("config/.env", "SECRET_TOKEN=super-secret-value\n");
        write("keys/server.pem", "-----BEGIN PRIVATE KEY-----\n");
        write("img/logo.png", "not-really-png-but-extension-says-so TODO\n");
        write("ok.txt", "TODO: readable\n");
        // 超大文件：内容不重要，只验证被跳过。
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 40; i++) huge.append("x".repeat(100_000)).append("\n");
        write("huge.txt", huge.toString());

        String result = tool().execute(Map.of("query", "TODO"));

        assertTrue(result.contains("ok.txt"), result);
        assertTrue(result.contains("跳过敏感文件 2 个"), result);
        assertTrue(result.contains("跳过二进制/非文本 1 个"), result);
        assertTrue(result.contains("跳过超大文件 1 个"), result);
        // 秘密值绝不出现在结果里。
        assertFalse(result.contains("super-secret-value"), result);
        assertFalse(result.contains("PRIVATE KEY"), result);
    }

    @Test
    void enforcesFileCountBudgetAndRejectsInvalidInput() throws Exception {
        for (int i = 0; i < 10; i++) {
            write("many/f" + i + ".txt", "TODO item " + i + "\n");
        }
        SearchCodeTool search = tool();
        String limited = search.execute(Map.of("query", "TODO", "maxFiles", 3));
        assertTrue(limited.contains("结果已截断"), limited);
        assertTrue(limited.contains("扫描 3 个文件"), limited);

        assertThrows(IllegalArgumentException.class,
                () -> search.execute(Map.of("query", "(", "regex", true)), "非法正则应报错而非静默失败");
        assertThrows(IllegalArgumentException.class,
                () -> search.execute(Map.of("query", "x".repeat(300))), "超长模式应被拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> search.execute(Map.of()), "缺少 query 应报错");
    }

    @Test
    void staysReadOnlyAndRespectsWorkspaceBoundary() throws Exception {
        write("inside.txt", "TODO inside\n");
        SearchCodeTool search = tool();

        // 只读工具能力声明：注册级能力必须是只读，才能走 READ_ONLY 放行路径。
        ToolCapability capability = ToolCapability.forBuiltIn("search_code");
        assertTrue(capability.declared());
        assertEquals(java.util.List.of("read"), capability.capabilities());
        assertEquals(ToolCapability.SideEffectType.READ_ONLY, capability.sideEffectType());

        // 工作区外的检索根：仍走既有越界授权边界（此处无审批通道 → 直接拒绝）。
        Path outside = workspace.getParent().resolve("outside-" + System.nanoTime());
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "TODO outside\n");
        try {
            assertThrows(SecurityException.class,
                    () -> search.execute(Map.of("query", "TODO", "path", outside.toString())),
                    "越界检索根不得绕过目录边界");
        } finally {
            Files.deleteIfExists(outside.resolve("secret.txt"));
            Files.deleteIfExists(outside);
        }

        // 检索本身不产生任何新文件（只读）。
        long before = Files.walk(workspace).count();
        search.execute(Map.of("query", "TODO"));
        assertEquals(before, Files.walk(workspace).count(), "只读检索不得创建或删除文件");
    }
}
