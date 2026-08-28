package com.zl.ai.gladosclaw.update;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 更新信息，对应服务端 update.json 的结构。
 */
@Data
public class UpdateInfo {

    /** 最新版本号，如 "2.1.0" */
    @JsonProperty("version")
    private String version;

    /** 发布日期 */
    @JsonProperty("releaseDate")
    private String releaseDate;

    /** 更新日志（支持多行） */
    @JsonProperty("changelog")
    private String changelog;

    /** 更新包下载地址 */
    @JsonProperty("downloadUrl")
    private String downloadUrl;

    /** 校验和，格式 "sha256:abc123..." */
    @JsonProperty("checksum")
    private String checksum;

    /** 最低前置版本（低于此版本无法直接更新） */
    @JsonProperty("minVersion")
    private String minVersion;

    /** 更新包文件大小（字节） */
    @JsonProperty("fileSize")
    private long fileSize;

    /** Base64URL/base64 Ed25519 signature over the downloaded zip bytes. */
    @JsonProperty("signature")
    private String signature;

    /** Ed25519 signature over the canonical metadata fields, excluding signatures. */
    @JsonProperty("metadataSignature")
    private String metadataSignature;

    /** Optional file manifest checked after extraction. */
    @JsonProperty("files")
    private List<ManifestEntry> files = new ArrayList<>();

    @Data
    public static class ManifestEntry {
        private String path;
        private String sha256;
        private long size;
    }
}
