package com.zl.ai.gladosclaw.skills;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
/**
 * 技能分类和市场元数据
 * <p>
 * 用于管理技能市场中所有可用技能的元数据信息，
 * 包括名称、描述、标签、作者、版本号和上传时间。
 * <p>
 * JSON 文件位置：workspace/registry.json
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SkillCategories {

    /**
     * 技能列表
     */
    @JsonProperty("skills")
    private List<SkillMetadata> skills;

    public SkillCategories() {
    }

    @Getter
    @Setter
    /**
     * 技能元数据
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SkillMetadata {

        /**
         * 技能名称（唯一标识）
         */
        private String name;

        /**
         * 当前版本号
         */
        private String version;

        /**
         * 技能描述
         */
        private String description;

        /**
         * 技能标签
         */
        private List<String> tags;

        /**
         * 上传人/作者
         */
        private String author;

        /**
         * 上传时间（ISO 8601 格式）
         */
        @JsonProperty("uploadTime")
        private String uploadTime;

        /**
         * 更新时间（ISO 8601 格式）
         */
        @JsonProperty("updateTime")
        private String updateTime;

        /**
         * 下载 URL（ZIP 包）
         */
        @JsonProperty("downloadUrl")
        private String downloadUrl;

        /**
         * GitHub 仓库地址（可选）
         */
        private String repo;

        /**
         * 技能子目录（可选）
         */
        private String subdir;

        public SkillMetadata() {
        }

        /**
         * 获取完整的安装标识符
         */
        public String getInstallSpecifier() {
            if (subdir != null && !subdir.isEmpty()) {
                return repo + "/" + subdir;
            }
            return repo != null ? repo : name;
        }
    }
}
