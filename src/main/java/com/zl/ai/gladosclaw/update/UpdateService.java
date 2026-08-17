package com.zl.ai.gladosclaw.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.GladosClaw;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 在线更新服务。
 *
 * <p>负责检测更新、下载更新包、解压并替换文件。
 * 通过生成外部批处理脚本来解决运行时文件占用问题。</p>
 *
 * <p>流程：
 * <ol>
 *   <li>从 updateUrl 拉取 update.json</li>
 *   <li>比较版本号，判断是否需要更新</li>
 *   <li>下载 zip 更新包到临时目录</li>
 *   <li>解压到临时目录</li>
 *   <li>生成 apply-update.bat 批处理脚本</li>
 *   <li>执行脚本（退出 JVM，由脚本完成文件替换和重启）</li>
 * </ol>
 */
public class UpdateService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("update");
    private static final ObjectMapper mapper = new ObjectMapper();

    private final Config config;
    private final Path appDir;          // 程序根目录（glados-v2\）
    private final Path tempDir;         // 临时目录

    // 下载/更新状态
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean applying = new AtomicBoolean(false);
    private final AtomicLong downloadedBytes = new AtomicLong(0);
    private volatile long totalBytes = 0;
    private volatile String downloadError = null;
    private volatile UpdateInfo latestUpdateInfo = null;
    private volatile Path downloadedZipPath = null;

    /** 内嵌的当前版本号（与 pom.xml 保持一致） */
    private static final String CURRENT_VERSION = GladosClaw.VERSION;

    public UpdateService(Config config) {
        this.config = config;
        this.appDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        try {
            this.tempDir = Files.createTempDirectory("glados-update-");
        } catch (IOException e) {
            throw new RuntimeException("Failed to create temp directory for updates", e);
        }
    }

    // ==================== 版本信息 ====================

    public String getCurrentVersion() {
        return CURRENT_VERSION;
    }

    // ==================== 检测更新 ====================

    /**
     * 从服务端拉取 update.json 并判断是否有新版本。
     *
     * @return 更新信息；无需更新时返回 null
     */
    public UpdateInfo checkForUpdates() throws IOException {
        String updateUrl = config.getUpdate().getUpdateUrl();
        if (updateUrl == null || updateUrl.isEmpty()) {
            throw new IOException("Update URL is not configured");
        }

        logger.info("Checking for updates", Map.of("url", updateUrl));

        HttpURLConnection conn = (HttpURLConnection) URI.create(updateUrl).toURL().openConnection();
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(10_000);
        conn.setRequestMethod("GET");

        int status = conn.getResponseCode();
        if (status != 200) {
            throw new IOException("Failed to fetch update info, HTTP " + status);
        }

        UpdateInfo info = mapper.readValue(conn.getInputStream(), UpdateInfo.class);
        conn.disconnect();

        if (info.getVersion() == null || info.getVersion().isEmpty()) {
            throw new IOException("Invalid update info: missing version");
        }

        if (!isNewerVersion(info.getVersion(), CURRENT_VERSION)) {
            logger.info("Already up to date",
                    Map.of("current", CURRENT_VERSION, "latest", info.getVersion()));
            return null;
        }

        logger.info("New version available",
                Map.of("current", CURRENT_VERSION, "latest", info.getVersion()));
        latestUpdateInfo = info;
        return info;
    }

    // ==================== 下载 ====================

    /**
     * 下载更新包到临时目录。可通过 {@link #getDownloadProgress()} 获取进度。
     */
    public Path downloadUpdate(UpdateInfo info) throws IOException {
        if (!downloading.compareAndSet(false, true)) {
            throw new IOException("Download already in progress");
        }

        try {
            downloadedBytes.set(0);
            totalBytes = info.getFileSize();
            downloadError = null;

            String url = info.getDownloadUrl();
            String filename = url.substring(url.lastIndexOf('/') + 1);
            if (filename.isEmpty()) {
                filename = "update.zip";
            }
            Path dest = tempDir.resolve(filename);

            logger.info("Downloading update", Map.of("url", url, "dest", dest.toString()));

            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(300_000); // 5 min for large files
            conn.setRequestMethod("GET");

            int status = conn.getResponseCode();
            if (status != 200) {
                throw new IOException("Download failed, HTTP " + status);
            }

            long contentLength = conn.getContentLengthLong();
            if (contentLength > 0) {
                totalBytes = contentLength;
            }

            long total = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = Files.newOutputStream(dest)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    total += n;
                    downloadedBytes.set(total);
                }
            }
            conn.disconnect();

            // 验证校验和
            if (info.getChecksum() != null && !info.getChecksum().isEmpty()) {
                String actual = computeSha256(dest);
                String expected = info.getChecksum();
                if (expected.startsWith("sha256:")) {
                    expected = expected.substring(7);
                }
                if (!actual.equalsIgnoreCase(expected)) {
                    Files.deleteIfExists(dest);
                    throw new IOException("Checksum verification failed");
                }
                logger.info("Checksum verified", Map.of("sha256", actual));
            }

            downloadedZipPath = dest;
            logger.info("Download complete", Map.of("size", total, "file", dest.toString()));
            return dest;
        } finally {
            downloading.set(false);
        }
    }

    // ==================== 应用更新 ====================

    /**
     * 解压并准备替换，生成 apply-update.bat 并执行。
     * 此方法执行后会退出 JVM。
     */
    public void applyUpdate(Path zipPath) throws IOException {
        if (!applying.compareAndSet(false, true)) {
            throw new IOException("Update already being applied");
        }

        try {
            logger.info("Applying update", Map.of("zip", zipPath.toString()));

            // 解压到临时子目录
            Path extractDir = tempDir.resolve("extracted");
            Files.createDirectories(extractDir);
            extractZip(zipPath, extractDir);

            // 生成批处理脚本（解决文件占用问题）
            Path batchFile = appDir.resolve("apply-update.bat");
            generateApplyScript(extractDir, appDir, batchFile);

            logger.info("Update prepared, executing apply script", Map.of("script", batchFile.toString()));

            // 新窗口中执行批处理：start "title" /min cmd /c script.bat
            // 这样即使 JVM 退出批处理也能独立运行
            new ProcessBuilder("cmd", "/c",
                    "start", "\"GLaDOS Update\"", "/min",
                    "cmd", "/c", "\"" + batchFile.toString() + "\"")
                    .directory(appDir.toFile())
                    .start();

            // 给脚本一点时间启动，然后退出 JVM
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
            }
            System.exit(0);
        } finally {
            applying.set(false);
        }
    }

    // ==================== 状态查询 ====================

    public boolean isDownloading() {
        return downloading.get();
    }

    public boolean isApplying() {
        return applying.get();
    }

    public double getDownloadProgress() {
        long total = totalBytes;
        if (total <= 0) return 0.0;
        return (double) downloadedBytes.get() / total;
    }

    public long getDownloadedBytes() {
        return downloadedBytes.get();
    }

    public long getTotalBytes() {
        return totalBytes;
    }

    public String getDownloadError() {
        return downloadError;
    }

    public UpdateInfo getLatestUpdateInfo() {
        return latestUpdateInfo;
    }

    public Path getDownloadedZipPath() {
        return downloadedZipPath;
    }

    // ==================== 内部方法 ====================

    /**
     * 比较两个语义化版本号，判断 v1 是否比 v2 新。
     */
    boolean isNewerVersion(String v1, String v2) {
        int[] parts1 = parseVersion(v1);
        int[] parts2 = parseVersion(v2);
        int len = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < len; i++) {
            int a = i < parts1.length ? parts1[i] : 0;
            int b = i < parts2.length ? parts2[i] : 0;
            if (a > b) return true;
            if (a < b) return false;
        }
        return false; // equal
    }

    private int[] parseVersion(String v) {
        // 去掉前导 v/V，取第一个连续数字段
        String cleaned = v.replaceFirst("^[vV]", "");
        String[] parts = cleaned.split("[^0-9]+");
        int[] result = new int[Math.min(parts.length, 4)];
        for (int i = 0; i < result.length; i++) {
            try {
                result[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                result[i] = 0;
            }
        }
        return result;
    }

    private void extractZip(Path zipPath, Path destDir) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(
                Files.newInputStream(zipPath)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path entryPath = destDir.resolve(entry.getName());
                // 安全：防止 Zip Slip 攻击
                if (!entryPath.normalize().startsWith(destDir.normalize())) {
                    throw new IOException("Bad zip entry: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    try (OutputStream out = Files.newOutputStream(entryPath)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = zis.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                    }
                }
            }
        }
    }

    private void generateApplyScript(Path sourceDir, Path targetDir, Path scriptPath)
            throws IOException {
        String src = sourceDir.toString();
        String dst = targetDir.toString();

        StringBuilder sb = new StringBuilder();
        sb.append("@echo off\r\n");
        sb.append("chcp 65001 >nul\r\n");
        sb.append("title GLaDOS Update\r\n");
        sb.append("set \"SRC=").append(src).append("\"\r\n");
        sb.append("set \"DST=").append(dst).append("\"\r\n");
        sb.append("set \"LOG=%DST%\\update.log\"\r\n");
        sb.append("echo ============================================ >\"%LOG%\"\r\n");
        sb.append("echo   GLaDOS Claw - Applying Update >>\"%LOG%\"\r\n");
        sb.append("echo ============================================ >>\"%LOG%\"\r\n");
        sb.append("echo.>>\"%LOG%\"\r\n");
        sb.append("echo [%date% %time%] Waiting for application to exit...>>\"%LOG%\"\r\n");

        sb.append("timeout /t 3 /nobreak >nul\r\n\r\n");

        // robocopy 镜像复制
        sb.append("echo [%date% %time%] Copying updated files...>>\"%LOG%\"\r\n");
        sb.append("robocopy \"%SRC%\" \"%DST%\" /E /XO /NP /NJH /NJS >>\"%LOG%\" 2>&1\r\n");
        sb.append("set RC=%ERRORLEVEL%\r\n");
        sb.append("if %RC% GEQ 8 goto :copy_failed\r\n\r\n");

        // 清理临时文件
        sb.append("echo [%date% %time%] Cleaning up temp files...>>\"%LOG%\"\r\n");
        sb.append("rd /s /q \"").append(sourceDir.getParent().toString()).append("\" 2>nul\r\n\r\n");

        // 重启应用
        sb.append("echo [%date% %time%] Restarting application...>>\"%LOG%\"\r\n");
        sb.append("cd /d \"%DST%\"\r\n");
        sb.append("if exist \"%DST%\\start.bat\" (\r\n");
        sb.append("    echo [%date% %time%] Update applied, restarting...>>\"%LOG%\"\r\n");
        sb.append("    start \"\" \"%DST%\\start.bat\"\r\n");
        sb.append(") else (\r\n");
        sb.append("    echo [%date% %time%] WARNING: start.bat not found!>>\"%LOG%\"\r\n");
        sb.append("    echo ============================================\r\n");
        sb.append("    echo   Update applied, but start.bat not found!\r\n");
        sb.append("    echo   Please manually start the application.\r\n");
        sb.append("    echo   Directory: %DST%\r\n");
        sb.append("    echo ============================================\r\n");
        sb.append("    pause\r\n");
        sb.append(")\r\n\r\n");

        // 删除自身（放在最后，通过启动新的 cmd 来删除）
        sb.append("start /b cmd /c \"timeout /t 2 /nobreak >nul & del \"%~f0\"\"\r\n");
        sb.append("exit /b 0\r\n\r\n");

        sb.append(":copy_failed\r\n");
        sb.append("echo [%date% %time%] ERROR: robocopy failed (code: %RC%)>>\"%LOG%\"\r\n");
        sb.append("echo ============================================\r\n");
        sb.append("echo   ERROR: Failed to copy updated files\r\n");
        sb.append("echo   robocopy exit code: %RC%\r\n");
        sb.append("echo   Check %LOG% for details\r\n");
        sb.append("echo ============================================\r\n");
        sb.append("pause\r\n");
        sb.append("exit /b 1\r\n");

        Files.writeString(scriptPath, sb.toString());
    }

    private String computeSha256(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException(e);
        }
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }
}
