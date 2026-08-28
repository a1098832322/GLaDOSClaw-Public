package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.LinkOption;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Installs dependencies for a user-requested Node.js plugin installation. */
public final class NodeDependencyInstaller {

    private static final long TIMEOUT_MINUTES = 10;
    private static final String AUTO_INSTALL_PROPERTY = "glados.plugins.autoInstallDependencies";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NodeDependencyInstaller() {}

    public static boolean isAutoInstallEnabled() {
        return Boolean.parseBoolean(System.getProperty(AUTO_INSTALL_PROPERTY, "true"));
    }

    /**
     * Runs npm in the plugin directory. The plugin directory is already
     * validated by MarketplaceArchiveInstaller, so no user-controlled path is
     * interpolated into a shell command.
     */
    public static Result install(Path pluginDir, String nodeExecutable, Consumer<String> output)
            throws IOException, InterruptedException {
        Objects.requireNonNull(pluginDir, "pluginDir");
        if (Files.isSymbolicLink(pluginDir) || !Files.isDirectory(pluginDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("插件目录无效或为符号链接: " + pluginDir);
        }
        if (!Files.isRegularFile(pluginDir.resolve("package.json"), LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(pluginDir.resolve("package.json"))) {
                throw new IOException("插件 package.json 不能是符号链接");
            }
            return new Result(true, "插件没有 package.json，无需安装 Node.js 依赖", 0);
        }
        if (!isAutoInstallEnabled()) {
            return new Result(true, "已按配置跳过 Node.js 依赖安装", 0);
        }

        Path packageBackup = prepareProductionPackage(pluginDir, output);
        try {
            String npm = resolveNpmExecutable(nodeExecutable);
            ProcessBuilder builder = new ProcessBuilder(npm, "install", "--omit=dev", "--no-audit", "--no-fund");
            builder.directory(pluginDir.toFile());
            builder.redirectErrorStream(true);
            addNodeDirectoryToPath(builder, nodeExecutable);
            Process process = builder.start();

            StringBuffer tail = new StringBuffer();
            Thread outputThread = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (output != null) output.accept(line);
                        synchronized (tail) {
                            if (tail.length() > 12_000) tail.delete(0, tail.length() - 8_000);
                            tail.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // The process result below is the authoritative failure state.
                }
            }, "npm-output-" + pluginDir.getFileName());
            outputThread.setDaemon(true);
            outputThread.start();

            if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                outputThread.join(5_000);
                return new Result(false, "npm install 超时（超过 " + TIMEOUT_MINUTES + " 分钟）\n" + tail, -1);
            }
            outputThread.join(5_000);
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                return new Result(false, "npm install 失败（退出码 " + exitCode + "）\n" + tail, exitCode);
            }
            return new Result(true, "Node.js 依赖安装完成", exitCode);
        } finally {
            restorePackageJson(pluginDir, packageBackup);
        }
    }

    /**
     * npm 会在 --omit=dev 前解析 devDependencies，因此 workspace:* 仍会导致 npm 失败。
     * 仅在安装期间临时移除开发依赖，原始 package.json 始终在 finally 中恢复。
     */
    private static Path prepareProductionPackage(Path pluginDir, Consumer<String> output) throws IOException {
        Path packageJson = pluginDir.resolve("package.json");
        ObjectNode root;
        try {
            root = (ObjectNode) MAPPER.readTree(Files.readString(packageJson, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("package.json 解析失败: " + e.getMessage(), e);
        }
        var devDependencies = root.get("devDependencies");
        boolean hasWorkspaceDependency = false;
        if (devDependencies != null && devDependencies.isObject()) {
            var fields = devDependencies.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getValue().isTextual() && entry.getValue().asText().startsWith("workspace:")) {
                    hasWorkspaceDependency = true;
                    break;
                }
            }
        }
        if (!hasWorkspaceDependency) return null;

        Path backup = Files.createTempFile(pluginDir, ".package-json-", ".backup");
        try {
            // 使用复制而不是移动，避免安装中途异常时 package.json 丢失。
            if (Files.isSymbolicLink(packageJson)) throw new IOException("插件 package.json 不能是符号链接");
            Files.copy(packageJson, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            root.remove("devDependencies");
            promotePeerDependencies(root, output);
            Files.writeString(packageJson, MAPPER.writeValueAsString(root) + System.lineSeparator(), StandardCharsets.UTF_8);
            if (output != null) output.accept("检测到 workspace 开发依赖，生产安装期间已临时跳过 devDependencies");
            return backup;
        } catch (IOException e) {
            if (Files.exists(backup)) {
                Files.copy(backup, packageJson, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        LinkOption.NOFOLLOW_LINKS);
                Files.deleteIfExists(backup);
            }
            throw e;
        } catch (RuntimeException e) {
            try {
                if (Files.exists(backup)) {
                    Files.copy(backup, packageJson, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            LinkOption.NOFOLLOW_LINKS);
                    Files.deleteIfExists(backup);
                }
            } catch (IOException restoreFailure) {
                e.addSuppressed(restoreFailure);
            }
            throw e;
        }
    }

    /** OpenClaw 将宿主运行时声明为 optional peer，但 GLaDOSClaw 需要在插件进程内提供它。 */
    private static void promotePeerDependencies(ObjectNode root, Consumer<String> output) {
        var peers = root.get("peerDependencies");
        if (peers == null || !peers.isObject()) return;
        ObjectNode dependencies = root.with("dependencies");
        var fields = peers.fields();
        java.util.List<String> promoted = new java.util.ArrayList<>();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!dependencies.has(entry.getKey())) {
                dependencies.set(entry.getKey(), entry.getValue());
                promoted.add(entry.getKey());
            }
        }
        if (output != null && !promoted.isEmpty()) {
            output.accept("已将插件运行所需 peerDependencies 纳入生产安装: " + String.join(", ", promoted));
        }
    }

    private static void restorePackageJson(Path pluginDir, Path backup) throws IOException {
        if (backup == null) return;
        Path packageJson = pluginDir.resolve("package.json");
        if (Files.isSymbolicLink(packageJson)) throw new IOException("插件 package.json 不能是符号链接");
        Files.copy(backup, packageJson, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                LinkOption.NOFOLLOW_LINKS);
        Files.deleteIfExists(backup);
    }

    private static String resolveNpmExecutable(String nodeExecutable) throws IOException {
        String configured = nodeExecutable == null || nodeExecutable.isBlank() ? "node" : nodeExecutable.trim();
        try {
            Path nodePath = configured.startsWith("~/")
                    ? Paths.get(System.getProperty("user.home"), configured.substring(2))
                    : Paths.get(configured);
            if (Files.isRegularFile(nodePath) && nodePath.getParent() != null) {
                Path npm = nodePath.getParent().resolve(isWindows() ? "npm.cmd" : "npm");
                if (Files.isRegularFile(npm)) return npm.toString();
            }
            if (configured.contains("/") || configured.contains("\\") || configured.startsWith("~")) {
                throw new IOException("配置的 Node.js 路径不是有效的 node 文件，或同目录没有 npm: " + configured);
            }
        } catch (RuntimeException ignored) {
            throw new IOException("配置的 Node.js 路径无效: " + configured, ignored);
        }
        return isWindows() ? "npm.cmd" : "npm";
    }

    /** npm 脚本通常通过 env node 启动，确保它也能找到配置的 Node.js。 */
    private static void addNodeDirectoryToPath(ProcessBuilder builder, String nodeExecutable) {
        if (nodeExecutable == null || nodeExecutable.isBlank()) return;
        try {
            String configured = nodeExecutable.trim();
            Path nodePath = configured.startsWith("~/")
                    ? Paths.get(System.getProperty("user.home"), configured.substring(2))
                    : Paths.get(configured);
            nodePath = nodePath.toAbsolutePath().normalize();
            if (Files.isRegularFile(nodePath) && nodePath.getParent() != null) {
                String currentPath = builder.environment().get("PATH");
                String nodeDirectory = nodePath.getParent().toString();
                builder.environment().put("PATH", currentPath == null || currentPath.isBlank()
                        ? nodeDirectory : nodeDirectory + File.pathSeparator + currentPath);
            }
        } catch (RuntimeException ignored) {
            // A bare node command is intentionally resolved by the normal PATH.
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    public record Result(boolean success, String message, int exitCode) {}
}
