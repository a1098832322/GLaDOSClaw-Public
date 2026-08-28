package com.zl.ai.gladosclaw.skills;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.RemoteUrlValidator;
import com.zl.ai.gladosclaw.marketplace.MarketplaceArchiveInstaller;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 技能安装器 - 处理技能的下载、解压和安装
 * <p>
 * 支持从 URL 下载 ZIP 包，解压到工作空间的 skills 目录，
 * 并更新 registry.json 中的版本信息。
 */
public class SkillInstaller {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("skills");
    private static final long MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024;
    private static final long MAX_EXTRACTED_BYTES = 200L * 1024 * 1024;
    private static final int MAX_ARCHIVE_ENTRIES = 10_000;

    private final String workspace;
    private final Path skillsDir;
    private final SkillCategoriesManager categoriesManager;

    public SkillInstaller(String workspace, SkillCategoriesManager categoriesManager) {
        this.workspace = workspace;
        this.skillsDir = Paths.get(workspace, "skills").toAbsolutePath().normalize();
        this.categoriesManager = categoriesManager;
    }

    /**
     * 安装技能（从 URL 下载 ZIP 并解压）
     *
     * @param skillName   技能名称
     * @param downloadUrl 下载 URL
     * @return 安装结果消息
     */
    public String installSkill(String skillName, String downloadUrl) {
        if (downloadUrl == null || downloadUrl.isEmpty()) {
            return "错误：缺少下载地址";
        }

        try {
            skillName = MarketplaceArchiveInstaller.safeInstallName(skillName, skillName);
        } catch (IOException e) {
            return "错误：技能名称非法，不能包含路径穿越: " + skillName;
        }
        Path targetDir = skillsDir.resolve(skillName).normalize();
        Path workSpaceTempDir = null;
        
        try {
            // 1. 使用系统随机临时目录，避免可预测目录被预置符号链接劫持。
            rejectSymlinkComponents(skillsDir);
            Files.createDirectories(skillsDir);
            rejectSymlinkComponents(skillsDir);
            workSpaceTempDir = Files.createTempDirectory(skillsDir, ".skill-install-");
            
            // 2. 下载 ZIP 文件到临时目录
            logger.info("Downloading skill", Map.of("name", skillName, "url", downloadUrl));
            Path tempZip = workSpaceTempDir.resolve(skillName + ".zip");
            
            downloadFile(downloadUrl, tempZip);

            // 3. 解压到临时目录
            unzip(tempZip, workSpaceTempDir);

            // 4. 检测并处理多余的根目录
            Path actualSkillDir = findActualSkillDirectory(workSpaceTempDir, skillName);
            
            // 5. 如果目标目录已存在，先删除（强制覆盖）
            if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(targetDir)) {
                    throw new IOException("技能安装目标不能是符号链接");
                }
                logger.info("Existing skill found, removing", Map.of("name", skillName));
                deleteDirectoryRecursively(targetDir);
            }
            
            // 6. 移动到目标位置（如果源目录和目标是同一个，则不需要移动）
            if (!actualSkillDir.equals(workSpaceTempDir)) {
                // 如果 actualSkillDir 是 workSpaceTempDir 的子目录，需要移动它
                Files.move(actualSkillDir, targetDir);
            } else {
                // 如果 actualSkillDir 就是 workSpaceTempDir 本身，需要将其内容移动到目标目录
                Files.createDirectories(targetDir);
                try (var stream = Files.list(workSpaceTempDir)) {
                    stream.forEach(source -> {
                        try {
                            Files.move(source, targetDir.resolve(source.getFileName()));
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });
                }
                // 删除空的临时目录
                Files.delete(workSpaceTempDir);
            }

            // 7. 清理临时文件
            if (Files.exists(workSpaceTempDir)) {
                deleteDirectoryRecursively(workSpaceTempDir);
            }

            // 8. 更新元数据
            SkillCategories.SkillMetadata skill = categoriesManager.getSkill(skillName);
            if (skill != null) {
                categoriesManager.updateSkillVersion(skillName, skill.getVersion());
            }

            logger.info("Skill installed successfully", Map.of("name", skillName));
            return "技能 " + skillName + " 安装成功";

        } catch (IOException e) {
            String errorMsg = e.getMessage();
            logger.error("Failed to install skill", Map.of(
                "name", skillName, 
                "error", errorMsg != null ? errorMsg : "Unknown error"
            ));
            // 打印完整堆栈信息到日志
            logger.error("Stack trace", e);
            // 清理临时文件
            try {
                if (workSpaceTempDir != null && Files.exists(workSpaceTempDir)) {
                    deleteDirectoryRecursively(workSpaceTempDir);
                }
            } catch (IOException cleanupEx) {
                logger.warn("Failed to cleanup temp files", Map.of("name", skillName, "error", cleanupEx.getMessage()));
            }
            // 返回更友好的错误信息
            if (errorMsg != null && errorMsg.contains("no SKILL.md found")) {
                return "技能包格式错误：缺少 SKILL.md 文件。请检查技能包是否包含 SKILL.md 文件。";
            }
            return "安装失败：" + errorMsg;
        }
    }

    /**
     * 从 URL 下载文件
     */
    private void downloadFile(String url, Path targetPath) throws IOException {
        downloadFile(url, targetPath, 0);
    }

    private void downloadFile(String url, Path targetPath, int redirectCount) throws IOException {
        if (redirectCount > 3) throw new IOException("下载重定向次数过多");
        RemoteUrlValidator.requirePublicHttps(url);
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(30000);
        connection.setReadTimeout(60000);

        int responseCode = connection.getResponseCode();
        if (responseCode >= 300 && responseCode < 400) {
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (location == null || location.isBlank()) throw new IOException("下载重定向缺少 Location");
            String redirected = new URL(new URL(url), location).toString();
            RemoteUrlValidator.requireSameHttpsOrigin(url, redirected);
            downloadFile(redirected, targetPath, redirectCount + 1);
            return;
        }
        if (responseCode != HttpURLConnection.HTTP_OK) {
            throw new IOException("HTTP error: " + responseCode);
        }
        long contentLength = connection.getContentLengthLong();
        if (contentLength > MAX_DOWNLOAD_BYTES) {
            throw new IOException("下载文件超过大小限制");
        }

        try (InputStream in = connection.getInputStream(); var out = Files.newOutputStream(targetPath)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int count;
            while ((count = in.read(buffer)) != -1) {
                total += count;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("下载文件超过大小限制");
                }
                out.write(buffer, 0, count);
            }
        } finally {
            connection.disconnect();
        }
    }

    /**
     * 解压 ZIP 文件到目标目录
     * <p>
     * 包含安全检查，防止路径遍历攻击
     */
    private void unzip(Path zipPath, Path targetDir) throws IOException {
        // 创建目标目录
        Files.createDirectories(targetDir);

        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
            ZipEntry entry;
            int entries = 0;
            long extractedBytes = 0;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IOException("ZIP 包文件数超过限制");
                }
                // 安全检查：防止路径遍历攻击
                if (!isSecurePath(entry.getName(), targetDir)) {
                    throw new IOException("ZIP 包包含非法路径: " + entry.getName());
                }

                Path filePath = targetDir.resolve(entry.getName()).normalize();
                rejectSymlinkPath(targetDir, filePath);
                
                if (entry.isDirectory()) {
                    Files.createDirectories(filePath);
                } else {
                    // 确保父目录存在
                    Files.createDirectories(filePath.getParent());
                    try (var out = Files.newOutputStream(filePath)) {
                        byte[] buffer = new byte[8192];
                        int count;
                        while ((count = zis.read(buffer)) != -1) {
                            extractedBytes += count;
                            if (extractedBytes > MAX_EXTRACTED_BYTES) {
                                throw new IOException("ZIP 包解压后超过大小限制");
                            }
                            out.write(buffer, 0, count);
                        }
                    }
                }
                
                zis.closeEntry();
            }
        }
    }

    /**
     * 检查路径是否安全（防止路径遍历攻击）
     */
    private boolean isSecurePath(String entryName, Path targetDir) throws IOException {
        Path canonicalTarget = targetDir.toAbsolutePath().normalize();
        Path resolvedPath = canonicalTarget.resolve(entryName).normalize();
        
        // 确保解析后的路径在目标目录内
        return resolvedPath.startsWith(canonicalTarget);
    }

    private void rejectSymlinkPath(Path root, Path candidate) throws IOException {
        Path absoluteRoot = root.toAbsolutePath().normalize();
        Path absoluteCandidate = candidate.toAbsolutePath().normalize();
        if (!absoluteCandidate.startsWith(absoluteRoot)) {
            throw new IOException("ZIP 包路径超出解压目录");
        }
        Path current = absoluteRoot;
        for (Path part : absoluteRoot.relativize(absoluteCandidate)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("ZIP 包路径包含符号链接: " + current);
            }
        }
    }

    private void rejectSymlinkComponents(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path part : absolute) {
            current = current == null ? part : current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("技能目录路径不能包含符号链接: " + current);
            }
        }
    }

    /**
     * 查找实际的技能目录
     * <p>
     * ZIP 文件可能包含一个根目录，例如：
     * - ywbl-error-code-duplicate-check/
     *   - SKILL.md
     *   - ...
     * 或者直接包含文件：
     * - SKILL.md
     * - ...
     * <p>
     * 此方法会检测并返回正确的技能目录路径。
     *
     * @param extractDir 解压后的临时目录
     * @param skillName  技能名称
     * @return 实际的技能目录路径
     * @throws IOException 如果无法找到有效的技能目录
     */
    private Path findActualSkillDirectory(Path extractDir, String skillName) throws IOException {
        // 列出解压目录中的所有内容
        java.util.List<Path> entries = new java.util.ArrayList<>();
        try (var stream = Files.list(extractDir)) {
            entries = stream.toList();
            
            logger.info("Extracted entries", Map.of(
                "skill", skillName,
                "count", String.valueOf(entries.size())
            ));
            
            // 如果只有一个子目录，且该子目录包含 SKILL.md，则使用该子目录
            if (entries.size() == 1 && Files.isDirectory(entries.get(0))) {
                Path singleSubdir = entries.get(0);
                Path skillFile = singleSubdir.resolve("SKILL.md");
                if (Files.exists(skillFile)) {
                    logger.info("Found nested root directory in ZIP", Map.of(
                        "skill", skillName,
                        "rootDir", singleSubdir.getFileName().toString()
                    ));
                    return singleSubdir;
                } else {
                    // 子目录不存在 SKILL.md，检查子目录中是否还有包含 SKILL.md 的子子目录
                    try (var subStream = Files.list(singleSubdir)) {
                        var subEntries = subStream.toList();
                        if (subEntries.size() == 1 && Files.isDirectory(subEntries.get(0))) {
                            Path subSubdir = subEntries.get(0);
                            Path subSkillFile = subSubdir.resolve("SKILL.md");
                            if (Files.exists(subSkillFile)) {
                                logger.info("Found deeply nested skill directory", Map.of(
                                    "skill", skillName,
                                    "rootDir", subSubdir.getFileName().toString()
                                ));
                                return subSubdir;
                            }
                        }
                    }
                }
            }
            
            // 如果解压目录直接包含 SKILL.md，则使用解压目录本身
            Path directSkillFile = extractDir.resolve("SKILL.md");
            if (Files.exists(directSkillFile)) {
                logger.info("ZIP contains files directly without root directory", Map.of(
                    "skill", skillName
                ));
                return extractDir;
            }
            
            // 其他情况，尝试查找包含 SKILL.md 的子目录
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    Path skillFile = entry.resolve("SKILL.md");
                    if (Files.exists(skillFile)) {
                        logger.info("Found skill directory in subdirectory", Map.of(
                            "skill", skillName,
                            "subdir", entry.getFileName().toString()
                        ));
                        return entry;
                    }
                }
            }
        }
        
        // 未找到 SKILL.md 文件，抛出异常
        logger.warn("No SKILL.md found in extracted files", Map.of(
            "skill", skillName,
            "extractDir", extractDir.toString(),
            "entriesCount", String.valueOf(entries.size())
        ));
        throw new IOException(
            "Invalid skill package: no SKILL.md found. Expected structure: skill-name/SKILL.md or SKILL.md"
        );
    }

    /**
     * 删除已安装的技能和对应的元数据
     *
     * @param skillName 技能名称
     * @return 卸载结果消息
     */
    public String uninstallSkill(String skillName) {
        try {
            skillName = MarketplaceArchiveInstaller.safeInstallName(skillName, skillName);
        } catch (IOException e) {
            return "卸载失败：技能名称非法";
        }
        Path skillDir = skillsDir.resolve(skillName).normalize();
        if (!skillDir.startsWith(skillsDir)) {
            return "卸载失败：技能路径非法";
        }
        
        if (!Files.exists(skillDir, LinkOption.NOFOLLOW_LINKS)) {
            return "技能不存在：" + skillName;
        }
        if (Files.isSymbolicLink(skillDir)) {
            return "卸载失败：技能目录不能是符号链接";
        }

        try {
            // 删除技能目录
            deleteDirectoryRecursively(skillDir);
            
            // 从元数据中移除
            categoriesManager.removeSkill(skillName);
            
            logger.info("Skill uninstalled", Map.of("name", skillName));
            return "技能 " + skillName + " 已卸载";
            
        } catch (IOException e) {
            logger.error("Failed to uninstall skill", Map.of("name", skillName, "error", e.getMessage()));
            return "卸载失败：" + e.getMessage();
        }
    }

    /**
     * 递归删除目录
     */
    private void deleteDirectoryRecursively(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var stream = Files.walk(path)) {
                stream.sorted((a, b) -> b.compareTo(a))
                      .forEach(p -> {
                          try {
                              Files.delete(p);
                          } catch (IOException e) {
                              logger.error("Failed to delete file", Map.of("path", p.toString(), "error", e.getMessage()));
                          }
                      });
            }
        } else {
            Files.delete(path);
        }
    }

    /**
     * 获取技能的本地版本
     *
     * @param skillName 技能名称
     * @return 版本号，如果未安装则返回 null
     */
    public String getLocalVersion(String skillName) {
        Path skillDir = skillsDir.resolve(skillName);
        Path skillFile = skillDir.resolve("SKILL.md");
        
        if (!Files.exists(skillFile)) {
            return null;
        }

        // 尝试从 SKILL.md 的 YAML 前置元数据中读取版本
        try {
            String content = Files.readString(skillFile);
            return extractVersionFromFrontmatter(content);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 从 SKILL.md 内容中提取版本号
     */
    private String extractVersionFromFrontmatter(String content) {
        // 查找 YAML 前置元数据
        int start = content.indexOf("---\n");
        if (start == -1) {
            return null;
        }
        
        int end = content.indexOf("---\n", start + 4);
        if (end == -1) {
            return null;
        }

        String frontmatter = content.substring(start + 4, end);
        
        // 查找 version 字段
        String[] lines = frontmatter.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.startsWith("version:")) {
                String version = line.substring("version:".length()).trim();
                // 移除引号
                version = version.replaceAll("^['\"]|['\"]$", "");
                return version;
            }
        }
        
        return null;
    }
}
