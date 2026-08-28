package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.cdimascio.dotenv.Dotenv;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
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
    
    private static final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    
    private static final String CONFIG_DIR = ".glados";      // 配置目录名
    private static final String CONFIG_FILE = "config.json";   // 配置文件名
    private static final String HOME_PREFIX = "~";             // 用户主目录前缀
    private static final char PATH_SEPARATOR = '/';            // 路径分隔符
    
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
        return config;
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
        
        // P1-PERSIST-02：主文件损坏时回退 .bak 备份
        Config config = com.zl.ai.gladosclaw.util.AtomicJsonStore.readJsonOrNull(
                configFile.toPath(), objectMapper, Config.class);
        if (config == null) {
            return Config.defaultConfig();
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
        if (path == null || path.isEmpty() || !path.startsWith(HOME_PREFIX)) {
            return path;
        }
        
        String home = System.getProperty("user.home");
        
        if (path.length() == 1) {
            return home;
        }
        
        if (path.charAt(1) == PATH_SEPARATOR) {
            return home + path.substring(1);
        }
        
        return path;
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
        applyChannelOverrides(config);
        applyProviderOverrides(config);
        applyToolsOverrides(config);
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
            // 如果 .env 文件不存在则忽略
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
     * 应用通道配置的环境变量覆盖。
     * 
     * @param config 配置对象
     */
    private static void applyChannelOverrides(Config config) {
        // do nothing
    }
    
    /**
     * 应用 Provider 配置的环境变量覆盖。
     * 
     * @param config 配置对象
     */
    private static void applyProviderOverrides(Config config) {
        if (config.getProviders() == null) config.setProviders(new ProvidersConfig());
        applyStringOverride("GLADOS_PROVIDERS_DASHSCOPE_API_KEY",
            config.getProviders().getDashscope()::setApiKey);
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
            setter.accept(Integer.parseInt(value));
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
            setter.accept(Double.parseDouble(value));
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
