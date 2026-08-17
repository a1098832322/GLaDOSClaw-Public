package com.zl.ai.gladosclaw.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 技能分类管理器 - 管理 registry.json 文件
 * <p>
 * 负责加载、保存和更新技能市场的元数据信息。
 */
public class SkillCategoriesManager {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("skills");
    private static final String CATEGORIES_FILE = "registry.json";
    private static final String RESOURCE_CATEGORIES_FILE = "SkillCategories.json";

    private final Path categoriesPath;
    private final Path resourceCategoriesPath;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private SkillCategories skillCategories;

    public SkillCategoriesManager(String workspace) {
        this.categoriesPath = Paths.get(workspace, CATEGORIES_FILE);
        // 资源目录下的 SkillCategories.json（用于打包到 JAR 中）
        this.resourceCategoriesPath = resolveResourceCategoriesPath();
        loadCategories();
    }

    /**
     * 解析资源目录下的 SkillCategories.json 路径
     * 优先使用项目源码目录，如果不存在则使用当前工作目录
     */
    private Path resolveResourceCategoriesPath() {
        // 尝试多个可能的路径
        String[] possiblePaths = {
            "src/main/resources/skills/" + RESOURCE_CATEGORIES_FILE,
            "../src/main/resources/skills/" + RESOURCE_CATEGORIES_FILE,
            RESOURCE_CATEGORIES_FILE
        };
        
        for (String pathStr : possiblePaths) {
            Path path = Paths.get(pathStr).toAbsolutePath().normalize();
            if (Files.exists(path.getParent())) {
                return path;
            }
        }
        
        // 如果都不存在，默认使用当前目录
        return Paths.get(RESOURCE_CATEGORIES_FILE).toAbsolutePath();
    }

    /**
     * 加载技能分类文件
     */
    private void loadCategories() {
        if (Files.exists(categoriesPath)) {
            try {
                skillCategories = objectMapper.readValue(
                        categoriesPath.toFile(),
                        SkillCategories.class
                );
                logger.info("Loaded skill categories", Map.of(
                        "path", categoriesPath.toString(),
                        "count", skillCategories.getSkills() != null ? skillCategories.getSkills().size() : 0
                ));
            } catch (IOException e) {
                logger.error("Failed to load skill categories", Map.of("error", e.getMessage()));
                skillCategories = new SkillCategories();
                skillCategories.setSkills(new ArrayList<>());
            }
        } else {
            // 文件不存在，创建空的
            skillCategories = new SkillCategories();
            skillCategories.setSkills(new ArrayList<>());
            logger.info("Created new skill categories file", Map.of("path", categoriesPath.toString()));
        }
    }

    /**
     * 保存技能分类文件
     */
    private void saveCategories() {
        try {
            Files.createDirectories(categoriesPath.getParent());
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(
                    categoriesPath.toFile(),
                    skillCategories
            );
            logger.debug("Saved skill categories", Map.of("path", categoriesPath.toString()));
            
            // 同步到资源目录的 SkillCategories.json
            syncToResourceFile();
        } catch (IOException e) {
            logger.error("Failed to save skill categories", Map.of("error", e.getMessage()));
        }
    }

    /**
     * 同步技能分类到资源目录的 SkillCategories.json
     * 这个文件会被打包到 JAR 中，作为默认的技能列表
     */
    private void syncToResourceFile() {
        try {
            // 确保父目录存在
            Files.createDirectories(resourceCategoriesPath.getParent());
            
            // 写入文件
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(
                    resourceCategoriesPath.toFile(),
                    skillCategories
            );
            
            logger.debug("Synced skill categories to resource file", 
                    Map.of("path", resourceCategoriesPath.toString()));
        } catch (IOException e) {
            // 这里只记录警告，不影响主流程
            logger.warn("Failed to sync to resource file", 
                    Map.of("path", resourceCategoriesPath.toString(), "error", e.getMessage()));
        }
    }

    /**
     * 获取所有技能
     */
    public List<SkillCategories.SkillMetadata> getAllSkills() {
        if (skillCategories.getSkills() == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(skillCategories.getSkills());
    }

    /**
     * 根据名称获取技能
     */
    public SkillCategories.SkillMetadata getSkill(String name) {
        if (skillCategories.getSkills() == null) {
            return null;
        }
        return skillCategories.getSkills().stream()
                .filter(s -> s.getName().equals(name))
                .findFirst()
                .orElse(null);
    }

    /**
     * 添加或更新技能
     */
    public void addOrUpdateSkill(SkillCategories.SkillMetadata skill) {
        if (skillCategories.getSkills() == null) {
            skillCategories.setSkills(new ArrayList<>());
        }

        // 查找现有技能
        SkillCategories.SkillMetadata existing = getSkill(skill.getName());
        if (existing != null) {
            // 更新现有技能
            existing.setVersion(skill.getVersion());
            existing.setDescription(skill.getDescription());
            existing.setTags(skill.getTags());
            existing.setAuthor(skill.getAuthor());
            existing.setUpdateTime(Instant.now().toString());
            if (skill.getDownloadUrl() != null) {
                existing.setDownloadUrl(skill.getDownloadUrl());
            }
            if (skill.getRepo() != null) {
                existing.setRepo(skill.getRepo());
            }
            if (skill.getSubdir() != null) {
                existing.setSubdir(skill.getSubdir());
            }
            logger.info("Updated skill", Map.of("name", skill.getName(), "version", skill.getVersion()));
        } else {
            // 添加新技能
            if (skill.getUploadTime() == null) {
                skill.setUploadTime(Instant.now().toString());
            }
            if (skill.getUpdateTime() == null) {
                skill.setUpdateTime(Instant.now().toString());
            }
            skillCategories.getSkills().add(skill);
            logger.info("Added new skill", Map.of("name", skill.getName()));
        }

        saveCategories();
    }

    /**
     * 更新技能版本
     */
    public void updateSkillVersion(String name, String newVersion) {
        SkillCategories.SkillMetadata skill = getSkill(name);
        if (skill != null) {
            skill.setVersion(newVersion);
            skill.setUpdateTime(Instant.now().toString());
            saveCategories();
            logger.info("Updated skill version", Map.of("name", name, "version", newVersion));
        } else {
            logger.warn("Skill not found for version update", Map.of("name", name));
        }
    }

    /**
     * 删除技能
     */
    public boolean removeSkill(String name) {
        if (skillCategories.getSkills() == null) {
            return false;
        }
        boolean removed = skillCategories.getSkills().removeIf(s -> s.getName().equals(name));
        if (removed) {
            saveCategories();
            logger.info("Removed skill", Map.of("name", name));
        }
        return removed;
    }

    /**
     * 批量添加技能
     */
    public void addSkills(List<SkillCategories.SkillMetadata> skills) {
        if (skills == null || skills.isEmpty()) {
            return;
        }
        if (skillCategories.getSkills() == null) {
            skillCategories.setSkills(new ArrayList<>());
        }
        for (SkillCategories.SkillMetadata skill : skills) {
            addOrUpdateSkill(skill);
        }
    }

    /**
     * 替换所有技能（清空现有数据后添加新数据）
     * 用于从市场同步时完全替换本地数据
     *
     * @param skills 新的技能列表
     */
    public void replaceAllSkills(List<SkillCategories.SkillMetadata> skills) {
        if (skills == null) {
            skills = new ArrayList<>();
        }
        // 直接替换，不清空再添加
        skillCategories.setSkills(new ArrayList<>(skills));
        saveCategories();
        logger.info("Replaced all skills", Map.of("count", skills.size()));
    }

    /**
     * 初始化默认技能（如果文件为空）
     */
    public void initializeDefaultSkills() {
        if (skillCategories.getSkills() == null || skillCategories.getSkills().isEmpty()) {
            List<SkillCategories.SkillMetadata> defaultSkills = new ArrayList<>();

            // 添加示例技能
            defaultSkills.add(createDefaultSkill(
                    "weather-skill",
                    "1.2.0",
                    "提供实时天气查询功能，支持全球主要城市",
                    "community",
                    "https://example.com/skills/weather-skill.zip"
            ));

            defaultSkills.add(createDefaultSkill(
                    "code-analyzer",
                    "2.0.1",
                    "代码质量分析工具，支持多种编程语言",
                    "dev-team",
                    "https://example.com/skills/code-analyzer.zip"
            ));

            defaultSkills.add(createDefaultSkill(
                    "data-visualizer",
                    "1.5.3",
                    "数据可视化工具，生成图表和报告",
                    "data-lab",
                    "https://example.com/skills/data-visualizer.zip"
            ));

            skillCategories.setSkills(defaultSkills);
            saveCategories();
            logger.info("Initialized default skills", Map.of("count", defaultSkills.size()));
        }
    }

    /**
     * 创建默认技能元数据
     */
    private SkillCategories.SkillMetadata createDefaultSkill(
            String name, String version, String description,
            String author, String downloadUrl) {
        SkillCategories.SkillMetadata skill = new SkillCategories.SkillMetadata();
        skill.setName(name);
        skill.setVersion(version);
        skill.setDescription(description);
        skill.setAuthor(author);
        skill.setDownloadUrl(downloadUrl);
        skill.setUploadTime(Instant.now().toString());
        skill.setUpdateTime(Instant.now().toString());
        return skill;
    }
}
