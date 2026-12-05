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

    /**
     * 更新包类型：full（完整包：jar + lib 依赖 + 启动脚本）/ incr（增量包：仅 jar）。
     * 默认 full，兼容未携带该字段的旧 update.json。
     *
     * <p>说明：该字段仅用于展示与信息提示，不参与应用逻辑 —— 应用脚本统一按
     * “把更新包内容覆盖到安装目录”处理，完整包与增量包均能正确应用，因此
     * 它不纳入 {@code canonicalMetadata} 的签名范围（避免破坏既有外部签名工具）。</p>
     */
    @JsonProperty("packageType")
    private String packageType = "full";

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
