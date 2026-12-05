package com.zl.ai.gladosclaw.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.GladosClaw;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.nio.charset.StandardCharsets;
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

    /** 下载包最大字节数（500MB 硬上限，防供应链投毒超大包） */
    private static final long MAX_DOWNLOAD_BYTES = 500L * 1024 * 1024;
    private static final long MAX_EXTRACTED_BYTES = 700L * 1024 * 1024;
    private static final int MAX_ARCHIVE_ENTRIES = 10000;

    // 下载/更新状态
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean applying = new AtomicBoolean(false);
    private final AtomicLong downloadedBytes = new AtomicLong(0);
    @Getter
    private volatile long totalBytes = 0;
    @Getter
    private volatile String downloadError = null;
    @Getter
    private volatile UpdateInfo latestUpdateInfo = null;
    @Getter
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

        // P0-SEC-04：强制 HTTPS（除非显式开启不安全 HTTP 例外）
        validateUpdateUrl(updateUrl);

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
        if (info.getMinVersion() != null && !info.getMinVersion().isBlank()
                && isNewerVersion(info.getMinVersion(), CURRENT_VERSION)) {
            throw new IOException("当前版本 " + CURRENT_VERSION + " 低于更新要求的最低版本 "
                    + info.getMinVersion());
        }
        verifyMetadataSignature(info);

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
            downloadError = "下载已在进行中";
            throw new IOException("Download already in progress");
        }

        Path destination = null;
        try {
            downloadedBytes.set(0);
            totalBytes = info.getFileSize();
            downloadError = null;

            String url = info.getDownloadUrl();
            if (url == null || url.isEmpty()) {
                throw new IOException("更新包下载地址缺失");
            }
            // P0-SEC-04：更新包同样强制 HTTPS（除非显式开启不安全 HTTP 例外）
            validateDownloadUrl(url, config.getUpdate().getUpdateUrl());

            // P0-SEC-04：校验和必填，缺失则拒绝应用，防止无完整性保护的投毒
            if (info.getChecksum() == null || info.getChecksum().isBlank()) {
                throw new IOException("更新包缺少校验和（checksum），已拒绝下载以保障完整性");
            }

            // 使用系统安全随机临时文件名，不让元数据或固定文件名参与路径构造。
            destination = Files.createTempFile(tempDir, "download-update-", ".zip");
            Path dest = destination;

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
            // P0-SEC-04：Content-Length 超限直接拒绝
            if (contentLength > MAX_DOWNLOAD_BYTES) {
                conn.disconnect();
                throw new IOException("更新包超过大小上限 (" + MAX_DOWNLOAD_BYTES / (1024 * 1024) + "MB)");
            }

            long total = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = Files.newOutputStream(dest)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    // 实际写入字节数超限立即中止（即使 Content-Length 缺失或造假）
                    if (total > MAX_DOWNLOAD_BYTES) {
                        out.close();
                        Files.deleteIfExists(dest);
                        throw new IOException("更新包超过大小上限 (" + MAX_DOWNLOAD_BYTES / (1024 * 1024) + "MB)");
                    }
                    out.write(buf, 0, n);
                    downloadedBytes.set(total);
                }
            }
            conn.disconnect();

            // 验证校验和（必填）
            String actual = computeSha256(dest);
            String expected = info.getChecksum();
            if (expected.startsWith("sha256:")) {
                expected = expected.substring(7);
            }
            if (!actual.equalsIgnoreCase(expected)) {
                Files.deleteIfExists(dest);
                throw new IOException("校验和验证失败（文件可能被篡改或下载不完整）");
            }
            logger.info("Checksum verified", Map.of("sha256", actual));
            verifySignature(dest, info);

            downloadedZipPath = dest;
            logger.info("Download complete", Map.of("size", total, "file", dest.toString()));
            return dest;
        } catch (IOException e) {
            if (destination != null && !destination.equals(downloadedZipPath)) {
                Files.deleteIfExists(destination);
            }
            downloadError = e.getMessage();
            throw e;
        } finally {
            downloading.set(false);
        }
    }

    /**
     * 校验更新源 URL：仅允许 http/https；默认强制 HTTPS。
     * 仅当配置显式开启 {@code allowInsecureHttp} 时才允许 HTTP（供本地/内网调试）。
     *
     * @throws IOException 校验失败时抛出
     */
    private void validateUpdateUrl(String url) throws IOException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            throw new IOException("无效的更新地址: " + url);
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IOException("更新地址缺少协议，必须为 https://");
        }
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IOException("更新地址协议不受支持: " + scheme);
        }
        if ("http".equals(scheme) && !config.getUpdate().isAllowInsecureHttp()) {
            throw new IOException("更新地址必须使用 HTTPS。如确需本地调试 HTTP 源，"
                    + "请在「环境配置 > 安全配置」中关闭「强制使用 HTTPS 更新源」（存在安全风险）");
        }
    }

    /**
     * A signed package is still unsafe when an attacker can replace update
     * metadata with a URL from an arbitrary host.  Downloads therefore stay on
     * the metadata host unless an operator explicitly trusts an asset host.
     */
    private void validateDownloadUrl(String downloadUrl, String metadataUrl) throws IOException {
        validateUpdateUrl(downloadUrl);
        URI download = URI.create(downloadUrl);
        URI metadata = URI.create(metadataUrl);
        String downloadAuthority = normalizeAuthority(download);
        if (downloadAuthority.equals(normalizeAuthority(metadata))) return;

        List<String> trustedHosts = config.getUpdate().getTrustedDownloadHosts();
        boolean explicitlyTrusted = trustedHosts != null && trustedHosts.stream()
                .filter(host -> host != null && !host.isBlank())
                .map(host -> host.trim().toLowerCase(Locale.ROOT))
                .anyMatch(host -> host.equals(downloadAuthority));
        if (!explicitlyTrusted) {
            throw new IOException("更新包下载域未受信任: " + downloadAuthority
                    + "；请使用与 updateUrl 相同的域，或配置 trustedDownloadHosts");
        }
    }

    private String normalizeAuthority(URI uri) throws IOException {
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IOException("更新地址缺少主机名");
        int port = uri.getPort();
        if (port < 0 || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)) {
            return host.toLowerCase(Locale.ROOT);
        }
        return (host + ":" + port).toLowerCase(Locale.ROOT);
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
            if (Files.isSymbolicLink(extractDir)) {
                throw new IOException("更新解压目录不能是符号链接");
            }
            Files.createDirectories(extractDir);
            if (Files.isSymbolicLink(extractDir)) {
                throw new IOException("更新解压目录不能是符号链接");
            }
            extractZip(zipPath, extractDir);
            verifyManifest(extractDir, latestUpdateInfo);

            // 生成批处理脚本（解决文件占用问题）
            Path batchFile = appDir.resolve("apply-update.bat");
            Path backupDir = appDir.getParent().resolve(".glados-update-backup-" + System.currentTimeMillis());
            generateApplyScript(extractDir, appDir, backupDir, batchFile);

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
        long extractedBytes = 0;
        int entries = 0;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(
                Files.newInputStream(zipPath)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) throw new IOException("更新包文件数超过限制");
                Path entryPath = destDir.resolve(entry.getName());
                // 安全：防止 Zip Slip 攻击
                if (!entryPath.normalize().startsWith(destDir.normalize())) {
                    throw new IOException("Bad zip entry: " + entry.getName());
                }
                rejectSymlinkPath(destDir, entryPath.normalize());
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    try (OutputStream out = Files.newOutputStream(entryPath)) {
                        byte[] buf = new byte[8192];
                        int n;
                    while ((n = zis.read(buf)) != -1) {
                        extractedBytes += n;
                        if (extractedBytes > MAX_EXTRACTED_BYTES) throw new IOException("更新包解压后超过大小限制");
                        out.write(buf, 0, n);
                        }
                    }
                }
            }
        }
    }

    private void rejectSymlinkPath(Path root, Path candidate) throws IOException {
        Path absoluteRoot = root.toAbsolutePath().normalize();
        Path absoluteCandidate = candidate.toAbsolutePath().normalize();
        if (!absoluteCandidate.startsWith(absoluteRoot)) {
            throw new IOException("Archive path outside extraction directory: " + candidate);
        }
        if (Files.isSymbolicLink(absoluteRoot)) {
            throw new IOException("Archive extraction directory cannot be a symbolic link: " + absoluteRoot);
        }
        Path current = absoluteRoot;
        for (Path part : absoluteRoot.relativize(absoluteCandidate)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Archive path contains symbolic link: " + current);
            }
        }
    }

    private void verifySignature(Path zip, UpdateInfo info) throws IOException {
        String trusted = config.getUpdate().getTrustedSigningPublicKey();
        if (trusted == null || trusted.isBlank()) {
            if (config.getUpdate().isAllowUnsignedUpdates()) {
                logger.warn("Unsigned update accepted because allowUnsignedUpdates is explicitly enabled");
                return;
            }
            throw new IOException("更新签名信任根未配置，已拒绝 checksum-only 更新；"
                    + "开发环境如需临时使用，请显式开启 allowUnsignedUpdates");
        }
        if (info.getSignature() == null || info.getSignature().isBlank()) {
            throw new IOException("更新包缺少签名，已拒绝应用");
        }
        try {
            byte[] keyBytes = decodeBase64(trusted);
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(keyBytes));
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(Files.readAllBytes(zip));
            if (!signature.verify(decodeBase64(info.getSignature()))) {
                throw new IOException("更新包签名验证失败");
            }
        } catch (IOException e) { throw e; }
        catch (Exception e) { throw new IOException("更新包签名格式无效", e); }
    }

    private void verifyMetadataSignature(UpdateInfo info) throws IOException {
        String trusted = config.getUpdate().getTrustedSigningPublicKey();
        if (trusted == null || trusted.isBlank()) {
            if (config.getUpdate().isAllowUnsignedUpdates()) {
                logger.warn("Unsigned update metadata accepted because allowUnsignedUpdates is explicitly enabled");
                return;
            }
            throw new IOException("更新元数据缺少信任根，已拒绝 checksum-only 更新");
        }
        if (info.getMetadataSignature() == null || info.getMetadataSignature().isBlank()) {
            throw new IOException("更新元数据缺少签名，已拒绝使用未绑定元数据的更新包");
        }
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(decodeBase64(trusted)));
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(canonicalMetadata(info).getBytes(StandardCharsets.UTF_8));
            if (!signature.verify(decodeBase64(info.getMetadataSignature()))) {
                throw new IOException("更新元数据签名验证失败");
            }
        } catch (IOException e) { throw e; }
        catch (Exception e) { throw new IOException("更新元数据签名格式无效", e); }
    }

    /** Stable, length-delimited representation avoids JSON ordering ambiguity. */
    String canonicalMetadata(UpdateInfo info) {
        StringBuilder out = new StringBuilder();
        appendMetadata(out, "version", info.getVersion());
        appendMetadata(out, "releaseDate", info.getReleaseDate());
        appendMetadata(out, "downloadUrl", info.getDownloadUrl());
        appendMetadata(out, "checksum", info.getChecksum());
        appendMetadata(out, "minVersion", info.getMinVersion());
        appendMetadata(out, "fileSize", Long.toString(info.getFileSize()));
        if (info.getFiles() != null) {
            info.getFiles().stream()
                    .sorted(Comparator.comparing(UpdateInfo.ManifestEntry::getPath,
                            Comparator.nullsFirst(String::compareTo)))
                    .forEach(entry -> {
                        appendMetadata(out, "file.path", entry.getPath());
                        appendMetadata(out, "file.sha256", entry.getSha256());
                        appendMetadata(out, "file.size", Long.toString(entry.getSize()));
                    });
        }
        return out.toString();
    }

    private void appendMetadata(StringBuilder out, String key, String value) {
        String safe = value == null ? "" : value;
        out.append(key.length()).append(':').append(key)
                .append(safe.length()).append(':').append(safe);
    }

    private void verifyManifest(Path extracted, UpdateInfo info) throws IOException {
        if (info == null || info.getFiles() == null || info.getFiles().isEmpty()) return;
        for (UpdateInfo.ManifestEntry entry : info.getFiles()) {
            if (entry == null || entry.getPath() == null || entry.getSha256() == null
                    || entry.getSha256().isBlank()) {
                throw new IOException("更新文件清单包含无效条目");
            }
            Path file = extracted.resolve(entry.getPath()).normalize();
            if (!file.startsWith(extracted.normalize()) || !Files.isRegularFile(file)) {
                throw new IOException("更新文件清单缺少文件: " + entry.getPath());
            }
            if (entry.getSize() > 0 && Files.size(file) != entry.getSize()) {
                throw new IOException("更新文件大小与清单不符: " + entry.getPath());
            }
            String expected = entry.getSha256().replaceFirst("^sha256:", "");
            if (!computeSha256(file).equalsIgnoreCase(expected)) {
                throw new IOException("更新文件清单校验失败: " + entry.getPath());
            }
        }
    }

    private byte[] decodeBase64(String value) {
        try { return Base64.getUrlDecoder().decode(value); }
        catch (IllegalArgumentException e) { return Base64.getDecoder().decode(value); }
    }

    private void generateApplyScript(Path sourceDir, Path targetDir, Path backupDir, Path scriptPath)
            throws IOException {
        String src = sourceDir.toString();
        String dst = targetDir.toString();

        StringBuilder sb = new StringBuilder();
        sb.append("@echo off\r\n");
        sb.append("chcp 65001 >nul\r\n");
        sb.append("title GLaDOS Update\r\n");
        sb.append("set \"SRC=").append(src).append("\"\r\n");
        sb.append("set \"DST=").append(dst).append("\"\r\n");
        sb.append("set \"BAK=").append(backupDir).append("\"\r\n");
        sb.append("set \"LOG=%DST%\\update.log\"\r\n");
        sb.append("echo ============================================ >\"%LOG%\"\r\n");
        sb.append("echo   GLaDOS Claw - Applying Update >>\"%LOG%\"\r\n");
        sb.append("echo ============================================ >>\"%LOG%\"\r\n");
        sb.append("echo.>>\"%LOG%\"\r\n");
        sb.append("echo [%date% %time%] Waiting for application to exit...>>\"%LOG%\"\r\n");

        sb.append("timeout /t 3 /nobreak >nul\r\n\r\n");

        // Preserve the old tree before replacing it. Copy failures and a
        // missing launcher automatically restore the backup.
        sb.append("echo [%date% %time%] Creating backup...>>\"%LOG%\"\r\n");
        sb.append("robocopy \"%DST%\" \"%BAK%\" /E /NP /NJH /NJS >>\"%LOG%\" 2>&1\r\n");
        sb.append("if %ERRORLEVEL% GEQ 8 goto :rollback\r\n\r\n");

        // robocopy 复制（覆盖语义：完整包含 jar+lib+脚本，增量包仅 jar，其余文件不动）
        sb.append("echo [%date% %time%] Copying updated files...>>\"%LOG%\"\r\n");
        sb.append("robocopy \"%SRC%\" \"%DST%\" /E /XO /NP /NJH /NJS >>\"%LOG%\" 2>&1\r\n");
        sb.append("set RC=%ERRORLEVEL%\r\n");
        sb.append("if %RC% GEQ 8 goto :copy_failed\r\n\r\n");

        // 清理旧版本 jar：只保留本次更新包携带的 jar，避免 start.bat 按字母序取到旧版本
        sb.append("for %%f in (\"%DST%\\glados-claw-*.jar\") do (\r\n");
        sb.append("    if not exist \"%SRC%\\%%~nxf\" del /q \"%%~f\"\r\n");
        sb.append(")\r\n\r\n");

        // 校验更新后存在可用 jar（完整包与增量包都必须至少有一个）
        sb.append("if not exist \"%DST%\\glados-claw-*.jar\" goto :rollback\r\n\r\n");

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
        sb.append(":rollback\r\n");
        sb.append("echo [%date% %time%] Rolling back from backup...>>\"%LOG%\"\r\n");
        sb.append("robocopy \"%BAK%\" \"%DST%\" /E /NP /NJH /NJS >>\"%LOG%\" 2>&1\r\n");
        sb.append("rd /s /q \"%BAK%\" 2>nul\r\n");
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
