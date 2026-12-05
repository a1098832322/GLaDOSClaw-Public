package com.zl.ai.gladosclaw.marketplace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.LinkOption;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Safe ZIP extraction used by ClawHub skill and plugin installers. */
public final class MarketplaceArchiveInstaller {
    private static final long MAX_EXTRACTED_BYTES = 200L * 1024 * 1024;
    private MarketplaceArchiveInstaller() {}

    public static Path extractAndInstall(Path archive, Path parent, String name, String requiredFile)
            throws IOException {
        validateName(name);
        Path absoluteParent = parent.toAbsolutePath().normalize();
        rejectSymlinkComponents(absoluteParent, "安装目录");
        Files.createDirectories(absoluteParent);
        rejectSymlinkComponents(absoluteParent, "安装目录");
        Path temp = Files.createTempDirectory(absoluteParent, ".clawhub-install-");
        Path target = absoluteParent.resolve(name).normalize();
        if (!absoluteParent.equals(target.getParent())) {
            throw new IOException("安装目标路径非法");
        }
        try {
            unzip(archive, temp);
            Path source = findPackageRoot(temp, requiredFile);
            if (source == null) throw new IOException("安装包中缺少 " + requiredFile);
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                rejectSymlink(target, "已有安装目标");
                backup = Files.createTempDirectory(absoluteParent, ".clawhub-backup-");
                Files.move(target, backup.resolve(name), StandardCopyOption.ATOMIC_MOVE);
            }
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                if (backup != null) deleteRecursively(backup);
            } catch (IOException e) {
                Files.deleteIfExists(target);
                if (backup != null && Files.exists(backup.resolve(name))) {
                    Files.move(backup.resolve(name), target, StandardCopyOption.ATOMIC_MOVE);
                    deleteRecursively(backup);
                }
                throw e;
            }
            return target;
        } finally {
            Files.deleteIfExists(archive);
            if (Files.exists(temp)) deleteRecursively(temp);
        }
    }

    /**
     * Converts a ClawHub/npm-like resource id to one safe single-directory name.
     * Scoped names such as {@code @openclaw/qqbot} become {@code openclaw-qqbot}.
     */
    public static String safeInstallName(String value, String fallback) throws IOException {
        String candidate = value == null || value.isBlank() ? fallback : value.trim();
        if (candidate == null || candidate.isBlank()) {
            throw new IOException("资源名称非法: " + candidate);
        }
        String[] parts = candidate.split("/", -1);
        if (parts.length > 2 || (parts.length == 2 && parts[0].startsWith("@"))) {
            if (parts.length != 2 || parts[0].length() < 2) {
                throw new IOException("资源名称非法: " + candidate);
            }
        }
        if (parts.length == 2 && parts[0].startsWith("@")) parts[0] = parts[0].substring(1);
        for (String part : parts) {
            if (part.isBlank() || ".".equals(part) || "..".equals(part)
                    || !part.matches("[A-Za-z0-9._-]+")) {
                throw new IOException("资源名称非法: " + candidate);
            }
        }
        String safe = String.join("-", parts);
        validateName(safe);
        return safe;
    }

    private static void unzip(Path archive, Path target) throws IOException {
        long extractedBytes = 0;
        try (ZipInputStream input = new ZipInputStream(Files.newInputStream(archive))) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                Path output = target.resolve(entry.getName()).normalize();
                if (!output.startsWith(target.toAbsolutePath().normalize())) {
                    throw new IOException("安装包包含非法路径: " + entry.getName());
                }
                rejectSymlinkPath(target, output);
                if (entry.isDirectory()) Files.createDirectories(output);
                else {
                    Files.createDirectories(output.getParent());
                    rejectSymlinkPath(target, output.getParent());
                    try (var file = Files.newOutputStream(output)) {
                        byte[] buffer = new byte[8192];
                        int count;
                        while ((count = input.read(buffer)) >= 0) {
                            extractedBytes += count;
                            if (extractedBytes > MAX_EXTRACTED_BYTES) {
                                throw new IOException("安装包解压后超过 200MB 限制");
                            }
                            file.write(buffer, 0, count);
                        }
                    }
                }
            }
        }
    }

    private static Path findPackageRoot(Path extracted, String requiredFile) throws IOException {
        if (requiredFile == null || requiredFile.isBlank()
                || Path.of(requiredFile).isAbsolute()
                || !extracted.resolve(requiredFile).toAbsolutePath().normalize()
                        .startsWith(extracted.toAbsolutePath().normalize())) {
            throw new IOException("安装包必需文件路径非法");
        }
        Path direct = extracted.resolve(requiredFile);
        if (Files.exists(direct)) return extracted;
        try (var children = Files.list(extracted)) {
            List<Path> dirs = children.filter(Files::isDirectory).toList();
            if (dirs.size() == 1 && Files.exists(dirs.get(0).resolve(requiredFile))) return dirs.get(0);
            for (Path dir : dirs) if (Files.exists(dir.resolve(requiredFile))) return dir;
        }
        return null;
    }

    private static void validateName(String name) throws IOException {
        if (name == null || name.isBlank() || !name.matches("[A-Za-z0-9._-]+")) {
            throw new IOException("资源名称非法: " + name);
        }
    }

    private static void rejectSymlink(Path path, String label) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException(label + "不能是符号链接: " + path);
    }

    private static void rejectSymlinkComponents(Path path, String label) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        // Parent paths may contain harmless platform-managed links (for
        // example macOS /var -> /private/var). The controlled install root
        // itself must not be a link; archive descendants are checked
        // separately by rejectSymlinkPath during extraction.
        rejectSymlink(absolute, label);
    }

    /** 检查 root 到 candidate 的每一级，避免解压跟随目录符号链接写到外部。 */
    private static void rejectSymlinkPath(Path root, Path candidate) throws IOException {
        Path absoluteRoot = root.toAbsolutePath().normalize();
        Path absoluteCandidate = candidate.toAbsolutePath().normalize();
        if (!absoluteCandidate.startsWith(absoluteRoot)) {
            throw new IOException("路径超出解压目录: " + candidate);
        }
        Path current = absoluteRoot;
        for (Path part : absoluteRoot.relativize(absoluteCandidate)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("安装包路径包含符号链接: " + current);
            }
        }
    }

    public static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var paths = Files.walk(path)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); }
                catch (IOException e) { throw new DeleteFailure(e); }
            });
        } catch (DeleteFailure e) { throw e.ioException; }
    }

    private static final class DeleteFailure extends RuntimeException {
        private final IOException ioException;
        private DeleteFailure(IOException e) { this.ioException = e; }
    }
}
