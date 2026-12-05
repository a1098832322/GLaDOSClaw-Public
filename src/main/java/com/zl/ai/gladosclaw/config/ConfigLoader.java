package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.cdimascio.dotenv.Dotenv;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import java.util.Map;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.IntConsumer;

/**
 * GLaDOS 配置加载器，支持从 JSON 文件和环境变量加载配置。
 * 
 * 核心功能：
 * - 从 JSON 文件加载配置（支持默认路径和自定义路径）
 * - 从环境变量覆盖配置（优先级高于 JSON 文件）
 * - 支持 .env 文件配置
 * - 保存配置到 JSON 文件
 * - 路径处理（~扩展为用户主目录）
 * 
 * 配置优先级：
 * 1. 系统环境变量（最高优先级）
 * 2. .env 文件
 * 3. config.json 文件
 * 4. 默认配置（最低优先级）
 * 
 * 支持的环境变量：
 * - GLADOS_AGENT_WORKSPACE：工作空间路径
 * - GLADOS_AGENT_MODEL：模型名称
 * - GLADOS_AGENT_MAX_TOKENS：最大 Token 数
 * - GLADOS_AGENT_TEMPERATURE：温度参数
 * - GLADOS_CHANNELS_*：通道配置
 * - GLADOS_PROVIDERS_*_API_KEY：Provider API 密钥
 * - GLADOS_TOOLS_*：工具配置
 * 
 * 使用示例：
 * - 加载默认配置：Config config = ConfigLoader.load();
 * - 加载指定配置：Config config = ConfigLoader.load("/path/to/config.json");
 * - 保存配置：ConfigLoader.save("/path/to/config.json", config);
 */
public class ConfigLoader {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("config");

    private static final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    
    private static final String CONFIG_DIR = ".glados";      // 配置目录名
    private static final String CONFIG_FILE = "config.json";   // 配置文件名
    private static Dotenv dotenv = null;  // .env 文件加载器
    
    /**
     * 从默认路径加载配置。
     * 
     * 默认路径为 ~/.glados/config.json
     * 
     * @return 配置对象
     * @throws IOException 读取配置文件失败
     */
    public static Config load() throws IOException {
        return load(getConfigPath());
    }
    
    /**
     * 从指定路径加载配置。
     * 
     * 加载流程：
     * 1. 如果配置文件存在，从文件加载
     * 2. 如果配置文件不存在，使用默认配置
     * 3. 应用环境变量覆盖
     * 
     * @param path 配置文件路径
     * @return 配置对象
     * @throws IOException 读取配置文件失败
     */
    public static Config load(String path) throws IOException {
        Config config = loadFromFile(path);
        applyEnvironmentOverrides(config);
        // Runtime paths are inferred only for empty settings.  The inferred
        // values remain in memory until the user explicitly saves the config.
        RuntimeEnvironmentDetector.apply(config.getAgent());
        enforceIsolationInvariants(config);
        return config;
    }

    /**
     * 启动路径的隔离安全闸门：身份碰撞必须 fail closed，拒绝启动。
     *
     * <p>这里只跑 {@link Config#isolationViolation()}（用户隔离不变量），不跑完整的
     * {@code Config.validate()}——后者要求已配置 Provider/API Key/工作空间，
     * 首次启动或纯 CLI 子命令读配置时本就不满足，不该因此拒绝加载。</p>
     *
     * <p>抛异常而不是记日志：碰撞意味着两个认证身份会折叠到同一个日记目录与
     * DREAMS.md 分区，属于跨账号读写共享，继续启动会写坏历史私有数据。</p>
     */
    private static void enforceIsolationInvariants(Config config) {
        if (config == null) return;
        config.isolationViolation().ifPresent(violation -> {
            throw new IllegalStateException(
                    "配置违反用户隔离不变量，已拒绝启动：" + violation
                            + "。请修正 config.json 中 team.users 的用户名（仅大小写不同的用户名"
                            + "会折叠到同一个日记存储身份）。");
        });
    }

    /**
     * Loads only the previous atomic config snapshot. Environment overrides are
     * deliberately not applied: callers use this for an explicit, user-visible
     * rollback preview and must inspect the persisted value as written.
     */
    public static Config loadBackup(String path) {
        if (path == null || path.isBlank()) return null;
        return com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                Paths.get(path).resolveSibling(Paths.get(path).getFileName() + ".bak"),
                objectMapper, Config.class);
    }

    /**
     * 从文件加载配置。
     * 
     * @param path 配置文件路径
     * @return 配置对象
     * @throws IOException 读取配置文件失败
     */
    private static Config loadFromFile(String path) throws IOException {
        File configFile = new File(path);
        if (!configFile.exists()) {
            return Config.defaultConfig();
        }
        
        try {
            JsonNode configuredModels = objectMapper.readTree(Files.readString(configFile.toPath()))
                    .path("models").path("definitions");
            for (JsonNode definition : configuredModels) {
                if (definition.path("responses_stateful").asBoolean()
                        && com.zl.ai.gladosclaw.providers.LLMProtocol.fromWire(definition.path("chat_protocol").asText())
                            != com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES) {
                    throw new IllegalArgumentException("responses_stateful 仅适用于 Responses 模型");
                }
                if (definition.hasNonNull("chat_protocol")) {
                    var protocol = com.zl.ai.gladosclaw.providers.LLMProtocol.fromWire(definition.path("chat_protocol").asText());
                    if (protocol == com.zl.ai.gladosclaw.providers.LLMProtocol.RESPONSES
                            && ("image".equals(definition.path("type").asText()) || "video".equals(definition.path("type").asText()))) {
                        throw new IllegalArgumentException("仅图片/视频模型不能配置 Responses 聊天协议");
                    }
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // Malformed JSON follows the existing atomic backup recovery path below.
        }

        // P1-PERSIST-02：主文件损坏时回退 .bak 备份
        Config config = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                configFile.toPath(), objectMapper, Config.class);
        if (config == null) {
            return Config.defaultConfig();
        }
        try {
            JsonNode raw = objectMapper.readTree(Files.readString(configFile.toPath()));
            JsonNode security = raw.path("agent").path("security");
            // E1：旧 SMART 被反序列化为 AUTO（见 ApprovalMode.fromWire），迁移是放宽方向，
            // 必须留痕让前端显示「自动（曾智能）」并给出一键切回 MANUAL 的入口。
            if (AgentSecurityConfig.ApprovalMode.isLegacySmart(security.path("approvalMode").asText(""))) {
                config.getAgent().getSecurity().markApprovalModeMigratedFromSmart();
                logger.warn("Legacy approval mode SMART migrated to AUTO", Map.of(
                        "path", configFile.getAbsolutePath(),
                        "hint", "UI should offer a one-click switch back to MANUAL"));
            }
            if (!security.has("approvalPolicyVersion")
                    || security.path("approvalPolicyVersion").asInt(1)
                    < AgentSecurityConfig.CURRENT_APPROVAL_POLICY_VERSION) {
                // 旧配置不迁移：直接采用新策略默认值（AUTO · 仅工作空间 · 默认规则 · AI 关闭）。
                config.getAgent().getSecurity().markApprovalPolicyMigrated();
            }
        } catch (Exception e) {
            logger.warn("Unable to inspect approval policy migration metadata", Map.of(
                    "path", configFile.getAbsolutePath(), "error", String.valueOf(e.getMessage())));
        }
        return config;
    }
    
    /**
     * 保存配置到指定路径。
     * 
     * 如果父目录不存在，会自动创建。
     * 
     * @param path 配置文件路径
     * @param config 配置对象
     * @throws IOException 写入配置文件失败
     */
    public static void save(String path, Config config) throws IOException {
        File configFile = new File(path);
        ensureParentDirectory(configFile);

        // P1-PERSIST-02：原子写入（临时文件 + fsync + 原子替换 + .bak 备份）
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(config);
        com.zl.ai.gladosclaw.util.AtomicJsonStore.write(configFile.toPath(), json);
    }

    /** First-run initialization only: never truncate or replace an existing configuration. */
    public static void saveNew(String path, Config config) throws IOException {
        Path destination = Paths.get(path);
        if (destination.getParent() != null) Files.createDirectories(destination.getParent());
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(config);
        java.nio.file.attribute.FileAttribute<?>[] permissions =
                destination.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? new java.nio.file.attribute.FileAttribute<?>[]{
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))}
                : new java.nio.file.attribute.FileAttribute<?>[0];
        try (var channel = java.nio.channels.FileChannel.open(destination,
                java.util.Set.of(java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE), permissions)) {
            var bytes = java.nio.ByteBuffer.wrap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
    }

    /**
     * 确保父目录存在。
     * 
     * @param file 文件对象
     */
    private static void ensureParentDirectory(File file) {
        File parentDir = file.getParentFile();
        if (parentDir != null) {
            parentDir.mkdirs();
        }
    }
    
    /**
     * 获取默认配置路径。
     * 
     * @return 默认配置路径 ~/.glados/config.json
     */
    public static String getConfigPath() {
        return Paths.get(System.getProperty("user.home"), CONFIG_DIR, CONFIG_FILE).toString();
    }
    
    /**
     * 将 ~ 扩展为用户主目录。
     * 
     * 支持以下格式：
     * - ~ 扩展为用户主目录
     * - ~/path 扩展为用户主目录/path
     * 
     * @param path 原始路径
     * @return 扩展后的路径
     */
    public static String expandHome(String path) {
        return PathResolver.expandHome(path);
    }
    
    /**
     * 应用环境变量覆盖到配置。
     * 
     * 加载流程：
     * 1. 尝试加载 .env 文件
     * 2. 应用各项配置的环境变量
     */
    private static void applyEnvironmentOverrides(Config config) {
        loadDotEnv();
        applyAgentOverrides(config);
        applyProviderOverrides(config);
        applyToolsOverrides(config);
        applyDreamingOverrides(config);
    }
    
    /**
     * 加载 .env 文件。
     */
    private static void loadDotEnv() {
        try {
            dotenv = Dotenv.configure()
                    .directory(".")
                    .ignoreIfMissing()
                    .load();
        } catch (Exception e) {
            logger.warn("Failed to load .env file", Map.of("error", String.valueOf(e.getMessage())));
        }
    }
    
    /**
     * 应用 Agent 配置的环境变量覆盖。
     * 
     * @param config 配置对象
     */
    private static void applyAgentOverrides(Config config) {
        applyStringOverride("GLADOS_AGENT_WORKSPACE", config.getAgent()::setWorkspace);
        applyStringOverride("GLADOS_AGENT_MODEL", config.getAgent()::setModel);
        applyIntOverride("GLADOS_AGENT_MAX_TOKENS", config.getAgent()::setMaxTokens);
        applyDoubleOverride("GLADOS_AGENT_TEMPERATURE", config.getAgent()::setTemperature);
    }
    
    /**
     * 应用梦境配置的环境变量覆盖（FR-DR-R09）。
     * 键名对齐配置键：GLADOS_DREAMING_ENABLED / GLADOS_DREAMING_FREQUENCY /
     * GLADOS_DREAMING_MODEL / GLADOS_DREAMING_MAX_PROMOTED_SNIPPET_TOKENS /
     * GLADOS_DREAMING_MAX_PRIOR_ENTRY_LOSS_FRACTION /
     * GLADOS_DREAMING_AUTOMATION_MODE / GLADOS_DREAMING_AUTOMATION_TIER。
     */
    private static void applyDreamingOverrides(Config config) {
        if (config.getDreaming() == null) config.setDreaming(new DreamingConfig());
        applyStringOverride("GLADOS_DREAMING_FREQUENCY", config.getDreaming()::setFrequency);
        applyStringOverride("GLADOS_DREAMING_MODEL", config.getDreaming()::setModel);
        applyBooleanOverride("GLADOS_DREAMING_ENABLED", config.getDreaming()::setEnabled);
        applyIntOverride("GLADOS_DREAMING_MAX_PROMOTED_SNIPPET_TOKENS",
                value -> config.getDreaming().getPhases().getDeep().setMaxPromotedSnippetTokens(value));
        applyDoubleOverride("GLADOS_DREAMING_MAX_PRIOR_ENTRY_LOSS_FRACTION",
                value -> config.getDreaming().getPhases().getDeep().setMaxPriorEntryLossFraction(value));
        // 自动化只开放模式与档位；阈值不经环境变量暴露，避免绕过服务端校验
        applyStringOverride("GLADOS_DREAMING_AUTOMATION_MODE",
                value -> config.getDreaming().getAutomation().setMode(value));
        applyStringOverride("GLADOS_DREAMING_AUTOMATION_TIER",
                value -> config.getDreaming().getAutomation().applyTier(value));
    }
    
    /**
     * 应用 Provider 配置的环境变量覆盖。
     * 
     * @param config 配置对象
     */
    private static void applyProviderOverrides(Config config) {
        if (config.getProviders() == null) config.setProviders(new ProvidersConfig());
        // 提供商已被用户删除、或全新安装尚未添加时跳过对应环境变量：updateProvider
        // 对不存在的名称会抛异常（不能让残留的 .env 键中断启动），且不应让已删除
        // 的提供商借环境变量复活。
        // 环境变量只覆盖配置中已存在的同名 Provider.
        applyStringOverride("GLADOS_PROVIDERS_DASHSCOPE_API_KEY",
            value -> applyProviderApiKeyOverride(config, "dashscope", value));
    }

    private static void applyProviderApiKeyOverride(Config config, String name, String apiKey) {
        if (config.getProviders().getByName(name) == null) {
            logger.info("Skip provider env override: provider was deleted", Map.of("provider", name));
            return;
        }
        config.getProviders().updateProvider(name, provider -> provider.setApiKey(apiKey));
    }
    
    /**
     * 应用工具配置的环境变量覆盖。
     * 
     * @param config 配置对象
     */
    private static void applyToolsOverrides(Config config) {
        if (config.getTools() == null) return;
        applyStringOverride("GLADOS_TOOLS_WEB_SEARCH_API_KEY",
            config.getTools().getWeb().getSearch()::setApiKey);
    }
    
    /**
     * 应用字符串类型的环境变量覆盖。
     * 
     * @param envKey 环境变量名
     * @param setter 设置方法引用
     */
    private static void applyStringOverride(String envKey, Consumer<String> setter) {
        String value = getEnv(envKey);
        if (value != null) {
            setter.accept(value);
        }
    }
    
    /**
     * 应用整数类型的环境变量覆盖。
     * 
     * @param envKey 环境变量名
     * @param setter 设置方法引用
     */
    private static void applyIntOverride(String envKey, IntConsumer setter) {
        String value = getEnv(envKey);
        if (value != null) {
            try { setter.accept(Integer.parseInt(value.trim())); }
            catch (NumberFormatException e) { logger.warn("Invalid integer environment override", Map.of("key", envKey)); }
        }
    }
    
    /**
     * 应用双精度浮点类型的环境变量覆盖。
     * 
     * @param envKey 环境变量名
     * @param setter 设置方法引用
     */
    private static void applyDoubleOverride(String envKey, DoubleConsumer setter) {
        String value = getEnv(envKey);
        if (value != null) {
            try { setter.accept(Double.parseDouble(value.trim())); }
            catch (NumberFormatException e) { logger.warn("Invalid decimal environment override", Map.of("key", envKey)); }
        }
    }
    
    /**
     * 应用布尔类型的环境变量覆盖。
     * 
     * @param envKey 环境变量名
     * @param setter 设置方法引用
     */
    private static void applyBooleanOverride(String envKey, java.util.function.Consumer<Boolean> setter) {
        String value = getEnv(envKey);
        if (value != null) {
            setter.accept(Boolean.parseBoolean(value));
        }
    }
    
    /**
     * 获取环境变量值。
     * 
     * 优先级：系统环境变量 > .env 文件
     * 
     * @param key 环境变量名
     * @return 环境变量值，如果不存在返回 null
     */
    private static String getEnv(String key) {
        // 首先检查系统环境变量
        String value = System.getenv(key);
        if (value != null) {
            return value;
        }
        
        // 然后检查 .env 文件
        if (dotenv != null) {
            return dotenv.get(key);
        }
        
        return null;
    }
}
