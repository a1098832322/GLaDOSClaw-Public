package com.zl.ai.gladosclaw.capability;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * 包文件访问的统一视图：local 包对应文件系统目录，builtin 包对应 classpath 资源。
 *
 * <p>加载、校验、内容哈希都通过该接口读文件，两条来源路径共享同一套逻辑。</p>
 */
interface PackFileAccess {

    /** 该包是否来自本地文件系统（决定 symlink 拒绝策略是否生效）。 */
    boolean isLocal();

    /** 读取文本文件；不存在或不可读返回 null。路径必须是包内相对路径（'/' 分隔）。 */
    String readText(String relPath);

    /** 文件是否存在。 */
    boolean exists(String relPath);

    /**
     * 递归列出子目录下全部常规文件，路径相对包根、'/' 分隔、按字典序排序。
     * 目录不存在返回空列表。本地目录中的符号链接不进入列表，记录在 {@link #symlinks()}。
     */
    List<String> listFiles(String relDir);

    /** 发现的符号链接相对路径（仅本地目录来源，builtin 恒为空）。 */
    List<String> symlinks();
}

/** 本地目录实现：不跟随符号链接，越界路径直接拒绝。 */
class FileSystemPackFiles implements PackFileAccess {

    private final Path root;
    private final List<String> symlinks = new ArrayList<>();

    FileSystemPackFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    Path root() {
        return root;
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public String readText(String relPath) {
        Path file = resolve(relPath);
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean exists(String relPath) {
        Path file = resolve(relPath);
        return file != null && Files.isRegularFile(file);
    }

    @Override
    public List<String> listFiles(String relDir) {
        Path dir = resolve(relDir);
        if (dir == null || !Files.isDirectory(dir)) return List.of();
        List<String> result = new ArrayList<>();
        // walk 不跟随目录符号链接；条目中的符号链接单独记录并在校验期拒绝
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                Path rel = root.relativize(file.toAbsolutePath().normalize());
                result.add(rel.toString().replace('\\', '/'));
            });
        } catch (IOException e) {
            return List.of();
        }
        recordSymlinks(dir);
        result.sort(String::compareTo);
        return List.copyOf(result);
    }

    private void recordSymlinks(Path dir) {
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isSymbolicLink).forEach(link -> {
                Path rel = root.relativize(link.toAbsolutePath().normalize());
                symlinks.add(rel.toString().replace('\\', '/'));
            });
        } catch (IOException ignored) {
            // 读取失败按"没有新符号链接"处理，已记录的不回滚
        }
    }

    @Override
    public List<String> symlinks() {
        return List.copyOf(symlinks);
    }

    /** 相对路径安全解析：规范化后必须仍落在包根内，禁止 ../ 越界。 */
    private Path resolve(String relPath) {
        if (relPath == null || relPath.isEmpty() || relPath.startsWith("/")) return null;
        Path file = root.resolve(relPath).normalize();
        if (!file.startsWith(root)) return null;
        return file;
    }
}

/** classpath 实现：覆盖 target/classes（file:）与 JAR（jar:）两种打包形态。 */
class ClasspathPackFiles implements PackFileAccess {

    private final String base;
    private final ClassLoader classLoader;

    ClasspathPackFiles(String base, ClassLoader classLoader) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.classLoader = classLoader;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    @Override
    public String readText(String relPath) {
        try (InputStream is = classLoader.getResourceAsStream(base + "/" + relPath)) {
            if (is == null) return null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
                return sb.toString();
            }
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean exists(String relPath) {
        return readText(relPath) != null;
    }

    @Override
    public List<String> listFiles(String relDir) {
        String dirPath = relDir == null || relDir.isEmpty() ? base : base + "/" + relDir;
        URL url = classLoader.getResource(dirPath);
        if (url == null) return List.of();
        String protocol = url.getProtocol().toLowerCase(Locale.ROOT);
        if ("file".equals(protocol)) return listFromDirectory(url, dirPath);
        if ("jar".equals(protocol)) return listFromJar(url, dirPath);
        return List.of();
    }

    @Override
    public List<String> symlinks() {
        return List.of();
    }

    private List<String> listFromDirectory(URL url, String dirPath) {
        try {
            Path dir = Path.of(url.toURI());
            List<String> result = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(dir)) {
                stream.filter(Files::isRegularFile)
                        .forEach(file -> result.add(relativizeAgainstBase(file, dir, dirPath)));
            }
            result.sort(String::compareTo);
            return List.copyOf(result);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 将 walk 出的绝对路径换算成"相对包根"的路径（去掉 base 前缀后补上 relDir）。 */
    private String relativizeAgainstBase(Path file, Path dir, String dirPath) {
        Path relToDir = dir.relativize(file.toAbsolutePath().normalize());
        String dirPrefix = dirPath.equals(base) ? "" : dirPath.substring(base.length() + 1) + "/";
        return (dirPrefix + relToDir.toString().replace('\\', '/'));
    }

    private List<String> listFromJar(URL url, String dirPath) {
        List<String> result = new ArrayList<>();
        String prefix = dirPath + "/";
        try {
            JarURLConnection connection = (JarURLConnection) url.openConnection();
            try (JarFile jar = connection.getJarFile()) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith(prefix)) continue;
                    result.add(name.substring(base.length() + 1));
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        result.sort(String::compareTo);
        return List.copyOf(result);
    }
}
