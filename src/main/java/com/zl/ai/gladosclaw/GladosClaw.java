package com.zl.ai.gladosclaw;

import com.zl.ai.gladosclaw.cli.*;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.function.Supplier;

/**
 * GLaDOS - 超轻量个人AI助手
 * 
 * 这是一个基于 Java 实现的个人 AI 助手命令行工具。
 * GLaDOS 提供了一套简洁的命令行接口，帮助用户管理 AI Agent、网关、定时任务等。
 * 
 * 主要功能：
 * - onboard: 新用户引导和初始化配置
 * - agent: AI Agent 管理
 * - gateway: 网关配置和管理
 * - status: 系统状态查看
 * - cron: 定时任务管理
 * - skills: 技能插件管理
 * 
 * 使用示例：
 * java -jar glados.jar version        # 查看版本信息
 * java -jar glados.jar                # 查看帮助信息
 * java -jar glados.jar agent list     # 执行特定命令
 */
public class GladosClaw {
    
    /** 当前软件版本号 - 从 version.properties 自动加载 */
    public static final String VERSION = loadVersion();
    
    /** 应用程序 Logo 符号 */
    public static final String LOGO = "💻";
    
    /**
     * 从 version.properties 文件加载版本号
     * @return 版本号字符串，如果加载失败则返回 "unknown"
     */
    private static String loadVersion() {
        Properties props = new Properties();
        try (InputStream is = GladosClaw.class.getClassLoader().getResourceAsStream("version.properties")) {
            if (is != null) {
                props.load(is);
                return props.getProperty("app.version", "unknown");
            }
        } catch (IOException e) {
            // 忽略异常，使用默认值
        }
        return "unknown";
    }
    
    /** 命令注册表，存储所有可用命令及其创建工厂 */
    private static final Map<String, Supplier<CliCommand>> COMMAND_REGISTRY;
    
    // 初始化命令注册表，注册所有支持的命令
    static {
        COMMAND_REGISTRY = new LinkedHashMap<>();
        COMMAND_REGISTRY.put("onboard", OnboardCommand::new);
        COMMAND_REGISTRY.put("agent", AgentCommand::new);
        COMMAND_REGISTRY.put("gateway", GatewayCommand::new);
        COMMAND_REGISTRY.put("status", StatusCommand::new);
        COMMAND_REGISTRY.put("cron", CronCommand::new);
        COMMAND_REGISTRY.put("skills", SkillsCommand::new);
        COMMAND_REGISTRY.put("packs", PacksCommand::new);
        COMMAND_REGISTRY.put("mcp", McpCommand::new);
        COMMAND_REGISTRY.put("pairing", PairingCommand::new);
        COMMAND_REGISTRY.put("channel", ChannelCommand::new);
        COMMAND_REGISTRY.put("security", SecurityCommand::new);
        COMMAND_REGISTRY.put("team", TeamCommand::new);
        COMMAND_REGISTRY.put("memory", MemoryCommand::new);
        COMMAND_REGISTRY.put("share", ShareCommand::new);
        COMMAND_REGISTRY.put("demo", DemoCommand::new);
        COMMAND_REGISTRY.put("easter-egg", EasterEggCommand::new);
    }
    
    /**
     * 注册命令
     * @param name 命令名称
     * @param supplier 命令工厂
     */
    public static void registerCommand(String name, Supplier<CliCommand> supplier) {
        COMMAND_REGISTRY.put(name, supplier);
    }

    /**
     * 应用程序主入口
     * 
     * 解析命令行参数并根据第一个参数执行相应的命令。
     * 如果没有提供参数或命令不存在，则显示帮助信息并退出。
     * 
     * 执行流程：
     * 1. 检查命令行参数是否存在
     * 2. 判断是否为版本查询命令
     * 3. 从注册表中查找对应的命令处理器
     * 4. 执行命令并处理返回结果
     * 5. 捕获并处理异常
     * 
     * @param args 命令行参数，第一个参数为命令名称，后续参数为命令的子参数
     */
    public static void main(String[] args) {
        System.exit(run(args));
    }

    /**
     * 执行应用程序逻辑
     * 
     * @param args 命令行参数
     * @return 退出码
     */
    public static int run(String[] args) {
        ProxySupport.initialize();
        // 优先处理带参数的命令
        if (args.length >= 1) {
            String command = args[0];
            
            try {
                // 优先检查是否为版本查询命令
                if (isVersionCommand(command)) {
                    System.out.println(LOGO + " glados v" + VERSION);
                    return 0;
                }
                
                // 提取子命令参数（去掉第一个命令名称）
                String[] subArgs = Arrays.copyOfRange(args, 1, args.length);
                
                // 从注册表中获取对应的命令处理器
                Supplier<CliCommand> commandSupplier = COMMAND_REGISTRY.get(command);
                if (commandSupplier != null) {
                    return commandSupplier.get().execute(subArgs);
                } else {
                    System.out.println("Unknown command: " + command);
                    printHelp();
                    return 1;
                }
            } catch (Exception e) {
                GladosClawLogger logger = GladosClawLogger.getLogger("main");
                String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                logger.error("Application error", Map.of("error", errorMsg));
                System.err.println("Error: " + errorMsg);
                return 1;
            }
        }
        
        // 无参数时，进入智能启动模式
        return smartStart();
    }
    
    /**
     * 智能启动模式：根据配置和JVM参数自动选择启动方式
     * 
     * @return 退出码
     */
    private static int smartStart() {
        try {
            // 1. 检查JVM启动参数 -DlaunchMode
            String launchMode = System.getProperty("launchMode");
            
            // 2. 检查配置文件是否存在
            String configPath = getConfigPath();
            File configFile = new File(configPath);
            boolean configExists = configFile.exists();
            
            // 3. 如果配置不存在，自动运行 onboard
            if (!configExists) {
                System.out.println(LOGO + " 检测到未初始化配置，开始初始化...");
                System.out.println();
                return new OnboardCommand().execute(new String[0]);
            }
            
            // 4. 配置存在，根据 launchMode 决定启动方式
            if (launchMode != null && !launchMode.isEmpty()) {
                return startByLaunchMode(launchMode);
            }
            
            // 5. 无 launchMode 参数，交互式询问用户
            return interactiveStart();
            
        } catch (Exception e) {
            GladosClawLogger logger = GladosClawLogger.getLogger("main");
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            logger.error("Smart start error", Map.of("error", errorMsg));
            System.err.println("Error: " + errorMsg);
            return 1;
        }
    }
    
    /**
     * 根据 launchMode 参数启动
     * 
     * @param launchMode 启动模式（agent 或 gateway）
     * @return 退出码
     */
    private static int startByLaunchMode(String launchMode) {
        switch (launchMode.toLowerCase()) {
            case "agent":
                System.out.println(LOGO + " 通过 JVM 参数启动 Agent 模式");
                try {
                    return new AgentCommand().execute(new String[0]);
                } catch (Exception e) {
                    System.err.println("Agent 启动失败: " + e.getMessage());
                    return 1;
                }
                
            case "gateway":
                System.out.println(LOGO + " 通过 JVM 参数启动 Gateway 模式");
                try {
                    return new GatewayCommand().execute(new String[0]);
                } catch (Exception e) {
                    System.err.println("Gateway 启动失败: " + e.getMessage());
                    return 1;
                }
                
            default:
                System.out.println("⚠ 未知的 launchMode: " + launchMode + "，使用交互式启动");
                return interactiveStart();
        }
    }
    
    /**
     * 交互式启动：询问用户选择启动模式
     * 
     * @return 退出码
     */
    private static int interactiveStart() {
        System.out.println(LOGO + " glados - Personal AI Assistant v" + VERSION);
        System.out.println();
        System.out.println("请选择启动模式：");
        System.out.println("  1. Agent 模式 - 直接与 Agent 交互");
        System.out.println("  2. Gateway 模式 - 启动网关服务器（多通道接入）");
        System.out.println();
        System.out.print("请输入选项 (1/2): ");
        
        Scanner scanner = new Scanner(System.in);
        String choice = scanner.nextLine().trim();
        
        switch (choice) {
            case "1":
                System.out.println();
                System.out.println("🚀 启动 Agent 模式...");
                System.out.println();
                try {
                    return new AgentCommand().execute(new String[0]);
                } catch (Exception e) {
                    System.err.println("Agent 启动失败: " + e.getMessage());
                    return 1;
                }
                
            case "2":
                System.out.println();
                System.out.println("🚀 启动 Gateway 模式...");
                System.out.println();
                try {
                    return new GatewayCommand().execute(new String[0]);
                } catch (Exception e) {
                    System.err.println("Gateway 启动失败: " + e.getMessage());
                    return 1;
                }
                
            default:
                System.out.println();
                System.out.println("⚠ 无效选项，已取消启动");
                return 1;
        }
    }
    
    /**
     * 获取配置文件路径
     * 
     * @return 配置文件路径
     */
    private static String getConfigPath() {
        return ConfigLoader.getConfigPath();
    }
    
    /**
     * 判断给定的命令字符串是否为版本查询命令
     * 
     * 支持以下版本查询命令格式：version, --version, -v
     * 
     * @param command 待检查的命令字符串
     * @return 如果是版本查询命令返回 true，否则返回 false
     */
    private static boolean isVersionCommand(String command) {
        return "version".equals(command) || "--version".equals(command) || "-v".equals(command);
    }
    
    /**
     * 打印帮助信息
     * 
     * 显示应用程序的版本信息、使用说明以及所有可用命令的列表。
     * 每个命令都会显示其名称和描述信息。
     */
    private static void printHelp() {
        System.out.println(LOGO + " glados - Personal AI Assistant v" + VERSION);
        System.out.println();
        System.out.println("Usage: glados <command>");
        System.out.println();
        System.out.println("Commands:");
        
        // 遍历命令注册表，打印所有可用命令及其描述
        for (Map.Entry<String, Supplier<CliCommand>> entry : COMMAND_REGISTRY.entrySet()) {
            CliCommand cmd = entry.getValue().get();
            System.out.println("  " + String.format("%-11s", entry.getKey()) + cmd.description());
        }
        
        // 添加版本命令的帮助信息
        System.out.println("  version     显示版本信息");
    }
}
