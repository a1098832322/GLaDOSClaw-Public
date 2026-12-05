package com.zl.ai.gladosclaw.update;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class UpdateServiceIntegrityTest {

    @TempDir
    Path tempDir;

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void downloadsFixtureAndRejectsTamperedChecksum() throws Exception {
        byte[] archive = zip("gladosclaw.jar", "fixture");
        String checksum = sha256(archive);
        startServer(archive);

        Config config = new Config();
        config.getUpdate().setAllowInsecureHttp(true);
        config.getUpdate().setUpdateUrl(baseUrl() + "/update.json");
        config.getUpdate().setAllowUnsignedUpdates(true);
        UpdateService service = new UpdateService(config);

        UpdateInfo info = new UpdateInfo();
        info.setDownloadUrl(baseUrl() + "/update.zip");
        info.setChecksum("sha256:" + checksum);
        Path downloaded = service.downloadUpdate(info);
        assertArrayEquals(archive, Files.readAllBytes(downloaded));

        info.setChecksum("00" + checksum.substring(2));
        assertThrows(IOException.class, () -> service.downloadUpdate(info));
    }

    @Test
    void metadataSignatureBindsAllSecurityRelevantFields() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        KeyPair pair = generator.generateKeyPair();
        Config config = new Config();
        config.getUpdate().setTrustedSigningPublicKey(Base64.getEncoder().encodeToString(
                pair.getPublic().getEncoded()));
        UpdateService service = new UpdateService(config);
        UpdateInfo info = new UpdateInfo();
        info.setVersion("2.5.0");
        info.setReleaseDate("2026-08-21");
        info.setDownloadUrl("https://updates.example.test/glados.zip");
        info.setChecksum("sha256:abc");
        info.setMinVersion("2.4.0");
        info.setFileSize(12);
        UpdateInfo.ManifestEntry entry = new UpdateInfo.ManifestEntry();
        entry.setPath("gladosclaw.jar");
        entry.setSha256("abc");
        entry.setSize(12);
        info.setFiles(List.of(entry));

        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(pair.getPrivate());
        signature.update(service.canonicalMetadata(info).getBytes(StandardCharsets.UTF_8));
        info.setMetadataSignature(Base64.getEncoder().encodeToString(signature.sign()));

        invokePrivate(service, "verifyMetadataSignature", info);
        info.setDownloadUrl("https://evil.example.test/glados.zip");
        assertThrows(IOException.class, () -> invokePrivate(service, "verifyMetadataSignature", info));
    }

    @Test
    void generatedApplyScriptContainsBackupValidationAndRollback() throws Exception {
        Config config = new Config();
        UpdateService service = new UpdateService(config);
        Path script = tempDir.resolve("apply-update.bat");
        Method method = UpdateService.class.getDeclaredMethod("generateApplyScript",
                Path.class, Path.class, Path.class, Path.class);
        method.setAccessible(true);
        method.invoke(service, tempDir.resolve("source"), tempDir.resolve("target"),
                tempDir.resolve("backup"), script);

        String content = Files.readString(script);
        assertTrue(content.contains("Creating backup"));
        assertTrue(content.contains("goto :rollback"));
        assertTrue(content.contains("robocopy \"%BAK%\" \"%DST%\""));
        assertTrue(content.contains("if not exist \"%DST%\\glados-claw-*.jar\" goto :rollback"));
        assertTrue(content.contains("for %%f in (\"%DST%\\glados-claw-*.jar\") do ("));
        assertTrue(content.contains("if not exist \"%SRC%\\%%~nxf\" del /q \"%%~f\""));
    }

    private void startServer(byte[] archive) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/update.zip", exchange -> {
            exchange.sendResponseHeaders(200, archive.length);
            exchange.getResponseBody().write(archive);
            exchange.close();
        });
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static byte[] zip(String name, String content) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return output.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out = new StringBuilder();
        for (byte value : digest) out.append(String.format("%02x", value));
        return out.toString();
    }

    private static void invokePrivate(UpdateService service, String name, Object argument) throws Exception {
        Method method = UpdateService.class.getDeclaredMethod(name, UpdateInfo.class);
        method.setAccessible(true);
        try {
            method.invoke(service, argument);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw e;
        }
    }
}
