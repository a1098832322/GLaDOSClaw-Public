package com.zl.ai.gladosclaw.capability;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 能力包清单（pack.json）的内存表示。
 *
 * <p>Jackson 绑定保持默认的"未知字段失败"语义（不使用
 * {@code @JsonIgnoreProperties(ignoreUnknown=true)}）：未知字段属于安全问题，
 * 由 {@link PackValidator} 做 allow-list 校验并在加载期拒绝，POJO 不静默吞掉。</p>
 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = false)
public class CapabilityPack {

    private int schemaVersion;
    private String id = "";
    private String version = "";
    private String name = "";
    private String description = "";
    private String icon = "";
    private List<String> domains = new ArrayList<>();
    private String status = "draft";
    private Triggers triggers = new Triggers();
    private Requires requires = new Requires();
    private Suggests suggests = new Suggests();
    private Preferences preferences = new Preferences();
    private List<String> checklist = new ArrayList<>();
    private Budget budget = new Budget();
    private Generator generator;
    /** Phase 2: explicit remote MCP declarations, each requiring separate user consent. */
    private List<Map<String, Object>> mcpServers = new ArrayList<>();

    /** 规范化：null 集合/映射替换为空容器，null 字符串替换为空串，保证消费者免判空。 */
    public void normalize() {
        if (domains == null) domains = new ArrayList<>();
        if (triggers == null) triggers = new Triggers();
        if (requires == null) requires = new Requires();
        if (suggests == null) suggests = new Suggests();
        if (preferences == null) preferences = new Preferences();
        if (checklist == null) checklist = new ArrayList<>();
        if (budget == null) budget = new Budget();
        if (mcpServers == null) mcpServers = new ArrayList<>();
        if (id == null) id = "";
        if (version == null) version = "";
        if (name == null) name = "";
        if (description == null) description = "";
        if (icon == null) icon = "";
        if (status == null) status = "draft";
        triggers.normalize();
        requires.normalize();
        suggests.normalize();
        preferences.normalize();
    }

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getIcon() { return icon; }
    public void setIcon(String icon) { this.icon = icon; }

    public List<String> getDomains() { return domains; }
    public void setDomains(List<String> domains) { this.domains = domains; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Triggers getTriggers() { return triggers; }
    public void setTriggers(Triggers triggers) { this.triggers = triggers; }

    public Requires getRequires() { return requires; }
    public void setRequires(Requires requires) { this.requires = requires; }

    public Suggests getSuggests() { return suggests; }
    public void setSuggests(Suggests suggests) { this.suggests = suggests; }

    public Preferences getPreferences() { return preferences; }
    public void setPreferences(Preferences preferences) { this.preferences = preferences; }

    public List<String> getChecklist() { return checklist; }
    public void setChecklist(List<String> checklist) { this.checklist = checklist; }

    public Budget getBudget() { return budget; }
    public void setBudget(Budget budget) { this.budget = budget; }

    public Generator getGenerator() { return generator; }
    public void setGenerator(Generator generator) { this.generator = generator; }

    public List<Map<String, Object>> getMcpServers() { return mcpServers; }
    public void setMcpServers(List<Map<String, Object>> mcpServers) { this.mcpServers = mcpServers; }

    /** 触发词与推荐打分配置。keywords 只允许 zh/en 两个语言键。 */
    public static class Triggers {
        private Map<String, List<String>> keywords = new LinkedHashMap<>();
        private List<String> patterns = new ArrayList<>();
        private List<String> negative = new ArrayList<>();
        private int minScore = 1;

        public void normalize() {
            if (keywords == null) keywords = new LinkedHashMap<>();
            if (patterns == null) patterns = new ArrayList<>();
            if (negative == null) negative = new ArrayList<>();
            keywords.replaceAll((k, v) -> v == null ? List.of() : v);
        }

        public Map<String, List<String>> getKeywords() { return keywords; }
        public void setKeywords(Map<String, List<String>> keywords) { this.keywords = keywords; }

        public List<String> getPatterns() { return patterns; }
        public void setPatterns(List<String> patterns) { this.patterns = patterns; }

        public List<String> getNegative() { return negative; }
        public void setNegative(List<String> negative) { this.negative = negative; }

        public int getMinScore() { return minScore; }
        public void setMinScore(int minScore) { this.minScore = minScore; }
    }

    /** 外部依赖声明，只用于可用性计算，不阻止启用。 */
    public static class Requires {
        private List<BinRequirement> bins = new ArrayList<>();
        private List<String> python = new ArrayList<>();
        private List<String> tools = new ArrayList<>();
        private List<String> skills = new ArrayList<>();
        /** Optional media model kinds used only for availability hints (image/video). */
        private List<String> models = new ArrayList<>();

        public void normalize() {
            if (bins == null) bins = new ArrayList<>();
            if (python == null) python = new ArrayList<>();
            if (tools == null) tools = new ArrayList<>();
            if (skills == null) skills = new ArrayList<>();
            if (models == null) models = new ArrayList<>();
            bins.removeIf(b -> b == null);
        }

        public List<BinRequirement> getBins() { return bins; }
        public void setBins(List<BinRequirement> bins) { this.bins = bins; }

        public List<String> getPython() { return python; }
        public void setPython(List<String> python) { this.python = python; }

        public List<String> getTools() { return tools; }
        public void setTools(List<String> tools) { this.tools = tools; }

        public List<String> getSkills() { return skills; }
        public void setSkills(List<String> skills) { this.skills = skills; }

        public List<String> getModels() { return models; }
        public void setModels(List<String> models) { this.models = models; }
    }

    /** 可执行依赖：anyOf 中任一可用即满足，hint 提供安装指引。 */
    public static class BinRequirement {
        private List<String> anyOf = new ArrayList<>();
        private String hint = "";

        public List<String> getAnyOf() { return anyOf; }
        public void setAnyOf(List<String> anyOf) { this.anyOf = anyOf; }

        public String getHint() { return hint; }
        public void setHint(String hint) { this.hint = hint; }
    }

    public static class Suggests {
        private List<String> packs = new ArrayList<>();

        public void normalize() {
            if (packs == null) packs = new ArrayList<>();
        }

        public List<String> getPacks() { return packs; }
        public void setPacks(List<String> packs) { this.packs = packs; }
    }

    /** 偏好声明。一期只允许 thinking.level，禁止 model/provider。 */
    public static class Preferences {
        private Thinking thinking;

        public void normalize() {
            // thinking 可以为 null：表示包不建议思考档位
        }

        public Thinking getThinking() { return thinking; }
        public void setThinking(Thinking thinking) { this.thinking = thinking; }
    }

    /** 思考档位建议，取值 minimal/low/medium/high/xhigh/max。 */
    public static class Thinking {
        private String level = "";

        public String getLevel() { return level; }
        public void setLevel(String level) { this.level = level; }
    }

    public static class Budget {
        private int maxPromptTokens = 1500;

        public int getMaxPromptTokens() { return maxPromptTokens; }
        public void setMaxPromptTokens(int maxPromptTokens) { this.maxPromptTokens = maxPromptTokens; }
    }

    /** 生成流水线写入的元数据。model 字段仅在此处允许（记录生成器，不是运行时模型）。 */
    public static class Generator {
        private String blueprintHash = "";
        private String generatorVersion = "";
        private String model = "";
        private String generatedAt = "";

        public String getBlueprintHash() { return blueprintHash; }
        public void setBlueprintHash(String blueprintHash) { this.blueprintHash = blueprintHash; }

        public String getGeneratorVersion() { return generatorVersion; }
        public void setGeneratorVersion(String generatorVersion) { this.generatorVersion = generatorVersion; }

        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }

        public String getGeneratedAt() { return generatedAt; }
        public void setGeneratedAt(String generatedAt) { this.generatedAt = generatedAt; }
    }

    /** 包来源。 */
    public enum Source { BUILTIN, LOCAL }

    /**
     * 已加载的能力包。
     *
     * @param manifest     规范化后的清单 POJO
     * @param source       来源（内置 / 本地）
     * @param root         包根目录；builtin 为 null（内容在 classpath）
     * @param packMarkdown PACK.md 全文
     * @param contentHash  内容哈希：规范 manifest JSON + PACK.md + 包内 skills/
     *                     references/scripts/evals 全部文件按路径排序后的 sha256，稳定不含时间
     * @param skillNames   包内技能（skills/&lt;name&gt;/SKILL.md）名称列表
     */
    public record Loaded(
            CapabilityPack manifest,
            Source source,
            Path root,
            String packMarkdown,
            String contentHash,
            List<String> skillNames) {

        public Loaded {
            skillNames = skillNames == null ? List.of() : List.copyOf(skillNames);
            packMarkdown = packMarkdown == null ? "" : packMarkdown;
            contentHash = contentHash == null ? "" : contentHash;
        }

        /** Classpath resources become readable files only when needed by tools. */
        public Path materialize(Path cacheRoot) {
            if (root != null) return root;
            Path target = cacheRoot.resolve(manifest.id + "@" + manifest.version).toAbsolutePath().normalize();
            Path rootTarget = cacheRoot.toAbsolutePath().normalize();
            if (!target.startsWith(rootTarget)) throw new IllegalArgumentException("非法内置包缓存路径");
            PackResources.copy(this, target);
            return target;
        }

        /** Human-reviewed copy operation writes to a fresh directory, never overwrites. */
        public void copyTo(Path target) { PackResources.copy(this, target); }

        public String skillDescription(String skillName) {
            return PackResources.skillDescription(this, skillName);
        }
    }
}
