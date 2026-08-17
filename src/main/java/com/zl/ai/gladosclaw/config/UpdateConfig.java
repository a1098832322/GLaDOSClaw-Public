package com.zl.ai.gladosclaw.config;

import lombok.Data;

/**
 * 在线更新配置。
 */
@Data
public class UpdateConfig {

    /** 更新检查 URL（指向服务端的 update.json） */
    private String updateUrl;

    /** 是否启用启动时自动检查更新 */
    private boolean autoCheckEnabled = true;

    public UpdateConfig() {
        // 默认不配置更新地址，管理员可在配置中填写自己的更新服务器
        this.updateUrl = "";
        this.autoCheckEnabled = true;
    }
}
