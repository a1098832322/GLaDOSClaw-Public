package com.zl.ai.gladosclaw.config;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 在线更新配置。
 */
@Data
public class UpdateConfig {

    /**
     * 默认 update.json 地址。正式地址通过系统属性或环境变量注入，避免把
     * 失效的公网 IP 固化在程序包中。
     */
    public static final String DEFAULT_UPDATE_URL = "";

    private static final String UPDATE_URL_PROPERTY = "glados.update.url";
    private static final String UPDATE_URL_ENV = "GLADOS_UPDATE_URL";

    /** 更新检查 URL（指向服务端的 update.json） */
    private String updateUrl;

    /** 是否启用启动时自动检查更新 */
    private boolean autoCheckEnabled = false;

    /**
     * 是否允许使用非 HTTPS 的更新源（默认 false）。
     * 仅用于用户在安全配置中显式关闭 HTTPS 校验后的本地/内网调试。
     */
    private boolean allowInsecureHttp = false;

    /** Base64-encoded Ed25519 public key used to verify update packages. */
    private String trustedSigningPublicKey;

    /**
     * Allows checksum-only updates only for explicitly configured development
     * environments. Production updates require a trusted signing public key.
     */
    private boolean allowUnsignedUpdates = false;

    /**
     * Additional download hosts trusted for signed update packages.  When empty,
     * packages must be downloaded from the same host as {@link #updateUrl}.
     */
    private List<String> trustedDownloadHosts = new ArrayList<>();

    public UpdateConfig() {
        String configuredUrl = System.getProperty(UPDATE_URL_PROPERTY);
        if (configuredUrl == null || configuredUrl.isBlank()) {
            configuredUrl = System.getenv(UPDATE_URL_ENV);
        }
        this.updateUrl = configuredUrl == null ? DEFAULT_UPDATE_URL : configuredUrl.trim();
        this.autoCheckEnabled = false;
    }
}
