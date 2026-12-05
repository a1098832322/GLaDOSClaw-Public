package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.BusClosedException;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import lombok.Getter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 所有消息通道的管理器
 *
 * 负责管理系统中所有可用的消息通道，包括初始化、启动、停止和消息路由：
 *
 * 核心职责：
 * - 通道初始化：发现 OpenClaw 插件声明的 channel
 * - 生命周期管理：统一管理所有通道的启动和停止
 * - 消息路由：将出站消息分发到正确的通道进行发送
 * - 状态监控：跟踪各通道的运行状态
 *
 * 支持的通道类型由已安装的 OpenClaw 插件动态决定。
 *
 * 设计特点：
 * - 动态配置：根据配置文件动态决定启用哪些通道
 * - 异步调度：出站消息分发在独立线程中进行
 * - 错误隔离：单个通道的故障不会影响其他通道
 * - 灵活扩展：支持注册自定义通道实现
 *
 */
public class ChannelManager implements com.zl.ai.gladosclaw.plugin.PluginLifecycleListener {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("channels");
    private static final int MAX_SEND_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 1000L;

    private final Map<String, Channel> channels = new ConcurrentHashMap<>();
    private final Map<String, String> channelPlugins = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> channelMetadata = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> channelSchemas = new ConcurrentHashMap<>();
    private final MessageBus bus;
    private final Config config;
    private final PluginManager pluginManager;
    @Getter
    private final PairingStore pairingStore;
    private final ChannelAdmissionService admissionService;
    private volatile boolean dispatchRunning = false;
    private final Map<String, Thread> dispatchThreads = new ConcurrentHashMap<>();

    public ChannelManager(Config config, MessageBus bus) {
        this(config, bus, null);
    }

    /** 通道生图命令依赖的直连生图服务（晚绑定，未设置时生图命令回可读错误）。 */
    private volatile com.zl.ai.gladosclaw.image.DirectImageModeService imageModeService;

    /** 注入直连生图服务（FR-13）：Web 与通道共用同一实现，保证协议与安全边界一致。 */
    public void setImageModeService(com.zl.ai.gladosclaw.image.DirectImageModeService imageModeService) {
        this.imageModeService = imageModeService;
    }

    public ChannelManager(Config config, MessageBus bus, PluginManager pluginManager) {
        this.config = config;
        this.bus = bus;
        this.pluginManager = pluginManager;
        this.pairingStore = new PairingStore(config.getWorkspacePath());
        this.admissionService = new ChannelAdmissionService(config, pairingStore);
        initChannels();
    }

    private void initChannels() {
        logger.info("Initializing channel manager");
        if (pluginManager != null) {
            pluginManager.addLifecycleListener(this);
            // PluginManager is initialized before ChannelManager during gateway
            // bootstrap. Channel plugins are the only plugins inspected here.
            for (var entry : pluginManager.listAll()) {
                if (entry.getManifest() != null && entry.getManifest().hasChannels() && entry.isActive()) {
                    registerPluginChannels(entry);
                }
            }
        }
        logger.info("Channel initialization completed", Map.of("enabled_channels", channels.size()));
    }

    @SuppressWarnings("unchecked")
    private void registerPluginChannels(com.zl.ai.gladosclaw.plugin.PluginEntry entry) {
        if (pluginManager == null || entry == null || entry.getManifest() == null || !entry.getManifest().hasChannels()) return;
        var bridge = pluginManager.bridgeFor(entry).orElse(null);
        if (bridge == null) return;
        var response = bridge.sendRequest(com.zl.ai.gladosclaw.plugin.BridgeProtocol.METHOD_CHANNEL_LIST, null);
        if (response == null || response.isError()) return;
        Object value = response.result.get("channels");
        if (!(value instanceof List<?> list)) return;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            String id = String.valueOf(raw.get("id"));
            if (id.isBlank() || "null".equals(id)) continue;
            Map<String, Object> meta = new HashMap<>();
            Object m = raw.get("meta"); if (m instanceof Map<?, ?> mm) mm.forEach((k, v) -> meta.put(String.valueOf(k), v));
            Object c = raw.get("capabilities"); if (c instanceof Map<?, ?> cm) cm.forEach((k, v) -> meta.put("capability." + k, v));
            Map<String, Object> openClawConfig = pluginConfig(entry, id);
            PluginChannel channel = new PluginChannel(id, id, entry.getId(), bridge, bus, openClawConfig,
                    List.of(), admissionService, workspacePath());
            // 通道显式生图命令（需求 §14 FR-13）：服务在 Gateway 引导后晚绑定，
            // 因此这里传取值函数而不是实例；未绑定时不拦截任何消息。
            channel.setImageCommandHandler(new ChannelImageCommandHandler(
                    () -> imageModeService, String.valueOf(workspacePath())));
            Channel old = channels.put(id, channel);
            if (old instanceof PluginChannel oldPlugin) {
                try { oldPlugin.close(); } catch (Exception e) { logger.warn("Failed to close replaced channel", Map.of("channel", id)); }
            } else if (old != null) try { old.stop(); } catch (Exception e) { logger.warn("Failed to stop replaced channel", Map.of("channel", id)); }
            channelPlugins.put(id, entry.getId());
            channelMetadata.put(id, meta);
            Map<String, Object> schema = resolveChannelSchema(entry, id, raw.get("configSchema"));
            if (schema.isEmpty()) channelSchemas.remove(id);
            else channelSchemas.put(id, schema);
            if (config.getChannels().isEnabled(id)) {
                startChannel(id, channel);
                startDispatcherIfNeeded(id);
            }
            logger.info("OpenClaw channel registered", Map.of("channel", id, "plugin", entry.getId()));
        }
    }

    /**
     * Uses the same schema sources as OpenClaw: the channel-specific manifest
     * descriptor is authoritative, followed by the runtime channel entry and
     * finally the plugin-level schema used by older plugins.
     */
    private Map<String, Object> resolveChannelSchema(com.zl.ai.gladosclaw.plugin.PluginEntry entry,
                                                     String channelId, Object runtimeSchema) {
        Map<String, Object> schema = entry.getManifest().getChannelConfigSchema(channelId);
        if (schema != null && !schema.isEmpty()) return schema;
        if (runtimeSchema instanceof Map<?, ?> rawSchema) {
            Map<String, Object> runtime = new HashMap<>();
            rawSchema.forEach((key, value) -> runtime.put(String.valueOf(key), value));
            if (!runtime.isEmpty()) return runtime;
        }
        Map<String, Object> pluginSchema = entry.getManifest().getConfigSchema();
        return pluginSchema == null ? Map.of() : pluginSchema;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pluginConfig(com.zl.ai.gladosclaw.plugin.PluginEntry entry, String channelId) {
        Map<String, Object> channelsConfig = new HashMap<>();
        Map<String, Object> channelConfig = new HashMap<>();
        Map<String, Object> pluginSettings = entry.getConfig() == null
                ? Map.of() : entry.getConfig();
        Object configuredChannels = pluginSettings.get("channels");
        if (configuredChannels instanceof Map<?, ?> rawChannels) {
            rawChannels.forEach((k, v) -> channelsConfig.put(String.valueOf(k), v));
            Object configuredChannel = channelsConfig.get(channelId);
            if (configuredChannel instanceof Map<?, ?> rawChannel) {
                rawChannel.forEach((k, v) -> channelConfig.put(String.valueOf(k), v));
            }
        } else {
            pluginSettings.forEach((key, value) -> {
                if (!"channels".equals(key)) channelConfig.put(key, value);
            });
        }
        Map<String, Object> userSettings = new HashMap<>(config.getChannels().state(channelId).getSettings());
        channelConfig.put("enabled", config.getChannels().isEnabled(channelId));
        channelConfig.putAll(userSettings);
        channelsConfig.put(channelId, channelConfig);
        Map<String, Object> root = new HashMap<>();
        root.put("channels", channelsConfig);
        return root;
    }

    private void startChannel(String name, Channel channel) {
        try { channel.start(); } catch (Exception e) {
            logger.error("Failed to start channel", Map.of("channel", name, "error", String.valueOf(e.getMessage())));
        }
    }

    /** 受控工作空间根目录；媒体附件只能引用其内部的文件。 */
    private java.nio.file.Path workspacePath() {
        String workspace = config.getWorkspacePath();
        if (workspace == null || workspace.isBlank()) return null;
        try {
            return java.nio.file.Path.of(workspace.replace("~", System.getProperty("user.home")))
                    .toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private synchronized void startDispatcherIfNeeded(String channelName) {
        if (!dispatchRunning || !config.getChannels().isEnabled(channelName)) return;
        Thread existing = dispatchThreads.get(channelName);
        if (existing != null && existing.isAlive()) return;
        Thread t = new Thread(() -> dispatchOutboundForChannel(channelName), "channel-dispatcher-" + channelName);
        t.setDaemon(true);
        dispatchThreads.put(channelName, t);
        t.start();
    }

    @Override public void onPluginEnabled(com.zl.ai.gladosclaw.plugin.PluginEntry entry) { registerPluginChannels(entry); }
    @Override public void onPluginDisabled(com.zl.ai.gladosclaw.plugin.PluginEntry entry) {
        if (entry == null) return;
        channelPlugins.entrySet().removeIf(item -> {
            if (!entry.getId().equals(item.getValue())) return false;
            Channel channel = channels.remove(item.getKey());
            if (channel instanceof PluginChannel pluginChannel) {
                try { pluginChannel.close(); } catch (Exception e) { logger.warn("Failed to close disabled channel", Map.of("channel", item.getKey())); }
            } else if (channel != null) try { channel.stop(); } catch (Exception e) { logger.warn("Failed to stop disabled channel", Map.of("channel", item.getKey())); }
            channelMetadata.remove(item.getKey());
            channelSchemas.remove(item.getKey());
            return true;
        });
    }
    @Override public void onPluginRefreshed(com.zl.ai.gladosclaw.plugin.PluginEntry entry) {
        onPluginDisabled(entry);
        if (entry.getManifest() != null && entry.getManifest().hasChannels() && entry.isActive()) {
            registerPluginChannels(entry);
        }
    }

    /**
     * 启动所有通道
     *
     * 按照以下顺序启动所有已配置的通道：
     * 1. 启动出站消息调度线程
     * 2. 依次启动每个已注册的通道
     * 3. 记录启动过程中的成功和失败情况
     *
     * 如果没有任何通道被启用，会记录警告信息。
     * 每个通道的启动都是独立的，一个通道的失败不会影响其他通道。
     */
    public void startAll() {
        if (channels.isEmpty()) {
            logger.warn("No channels enabled");
            return;
        }

        logger.info("Starting all channels");

        // 为每个通道启动独立的出站调度线程，各通道消费者只消费自己通道的消息
        dispatchRunning = true;
        for (String channelName : channels.keySet()) {
            if (!config.getChannels().isEnabled(channelName)) continue;
            startDispatcherIfNeeded(channelName);
        }

        // 启动所有通道
        for (Map.Entry<String, Channel> entry : channels.entrySet()) {
            String channelName = entry.getKey();
            Channel channel = entry.getValue();
            if (!config.getChannels().isEnabled(channelName)) continue;

            logger.info("Starting channel", Map.of("channel", channelName));
            try {
                channel.start();
            } catch (Exception e) {
                logger.error("Failed to start channel", Map.of(
                        "channel", channelName,
                        "error", e.getMessage()
                ));
            }
        }

        logger.info("All channels started");
    }

    /**
     * 停止所有通道
     *
     * 按照以下顺序优雅地停止所有通道：
     * 1. 停止出站消息调度线程
     * 2. 依次停止每个已启动的通道
     * 3. 记录停止过程中的状态
     *
     * 使用interrupt()方法通知调度线程退出，
     * 各通道应该实现适当的清理逻辑来处理停止请求。
     */
    public void stopAll() {
        logger.info("Stopping all channels");

        dispatchRunning = false;
        for (Thread dispatchThread : dispatchThreads.values()) {
            dispatchThread.interrupt();
        }
        dispatchThreads.clear();

        for (Map.Entry<String, Channel> entry : channels.entrySet()) {
            String channelName = entry.getKey();
            Channel channel = entry.getValue();

            logger.info("Stopping channel", Map.of("channel", channelName));
            try {
                if (channel instanceof PluginChannel pluginChannel) pluginChannel.close();
                else channel.stop();
            } catch (Exception e) {
                logger.error("Error stopping channel", Map.of(
                        "channel", channelName,
                        "error", e.getMessage()
                ));
            }
        }

        logger.info("All channels stopped");
    }

    /**
     * 指定通道的出站消息调度循环
     *
     * 每个通道独立运行此方法，只消费属于自己通道的出站消息，互不干扰。
     * 当 dispatchRunning 为 false 或总线关闭时退出循环。
     *
     * @param channelName 负责调度的通道名称
     */
    private void dispatchOutboundForChannel(String channelName) {
        logger.info("Outbound dispatcher started", Map.of("channel", channelName));

        Channel channel = channels.get(channelName);
        if (channel == null) {
            logger.warn("Dispatcher started for unknown channel, exiting", Map.of("channel", channelName));
            return;
        }

        while (dispatchRunning && config.getChannels().isEnabled(channelName)) {
            try {
                OutboundMessage msg = bus.subscribeOutbound(channelName, 1, java.util.concurrent.TimeUnit.SECONDS);
                if (msg == null) {
                    continue;
                }

                // 消息发送重试逻辑
                boolean sendSuccess = false;
                Exception lastException = null;

                for (int retry = 0; retry <= MAX_SEND_RETRIES; retry++) {
                    try {
                        channel.send(msg);
                        sendSuccess = true;
                        break;
                    } catch (Exception e) {
                        lastException = e;
                        if (retry < MAX_SEND_RETRIES) {
                            try {
                                Thread.sleep(RETRY_DELAY_MS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }

                if (!sendSuccess) {
                    logger.error("Failed to send message after retries", Map.of(
                            "channel", channelName,
                            "chat_id", msg.getChatId(),
                            "retries", String.valueOf(MAX_SEND_RETRIES),
                            "error", lastException != null ? lastException.getMessage() : "unknown"
                    ));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (BusClosedException e) {
                logger.info("MessageBus closed, stopping dispatcher", Map.of("channel", channelName));
                break;
            } catch (Exception e) {
                logger.error("Error dispatching outbound message", Map.of(
                        "channel", channelName,
                        "error", e.getMessage()
                ));
            }
        }

        logger.info("Outbound dispatcher stopped", Map.of("channel", channelName));
    }

    /**
     * 根据名称获取通道
     *
     * 根据通道名称查找已注册的通道实例。
     *
     * @param name 通道名称（如"telegram"、"discord"等）
     * @return 对应的通道实例，如果未找到则返回空Optional
     */
    public Optional<Channel> getChannel(String name) {
        return Optional.ofNullable(channels.get(name));
    }

    /**
     * 获取所有通道的状态
     *
     * 返回系统中所有已注册通道的当前状态信息，包括：
     * - 是否已启用
     * - 是否正在运行
     *
     * 主要用于健康检查和监控面板显示。
     *
     * @return 包含各通道状态信息的映射
     */
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        for (Map.Entry<String, Channel> entry : channels.entrySet()) {
            Map<String, Object> channelStatus = new HashMap<>();
            channelStatus.put("enabled", config.getChannels().isEnabled(entry.getKey()));
            channelStatus.put("running", entry.getValue().isRunning());
            channelStatus.put("pluginId", channelPlugins.get(entry.getKey()));
            channelStatus.put("meta", channelMetadata.getOrDefault(entry.getKey(), Map.of()));
            // FR-CH-R01：契约化类型 / 脱敏身份 / 结构化健康状态
            channelStatus.put("type", entry.getValue().channelType());
            channelStatus.put("identity", entry.getValue().identity());
            ChannelHealth health = entry.getValue().health();
            channelStatus.put("health", health.state());
            channelStatus.put("healthy", health.healthy());
            channelStatus.put("lastError", health.lastError() == null ? "" : health.lastError());
            // FR-BOT-M03：Web 控制台展示"文本/图片/文件"能力状态
            channelStatus.put("capabilities", entry.getValue().capabilities().describe());
            status.put(entry.getKey(), channelStatus);
        }
        return status;
    }

    public Map<String, Object> getChannelSchema(String channelName) {
        return channelSchemas.getOrDefault(channelName, Map.of());
    }

    public List<PairingStore.PairingRecord> listPairings(String channelName) {
        return pairingStore.list(channelName);
    }

    public PairingStore.ApprovalResult approvePairing(String channelName, String code, String approvedBy) {
        return pairingStore.approve(channelName, code, approvedBy);
    }

    public boolean revokePairing(String channelName, String userId) {
        return pairingStore.revoke(channelName, userId);
    }

    public boolean rejectPairing(String channelName, String userId) {
        return pairingStore.reject(channelName, userId);
    }

    /**
     * 获取启用的通道名称列表
     *
     * 返回当前系统中所有已启用通道的名称列表。
     *
     * @return 通道名称列表
     */
    public List<String> getEnabledChannels() {
        return channels.keySet().stream().filter(name -> config.getChannels().isEnabled(name)).toList();
    }

    /**
     * 注册通道
     *
     * 动态注册一个新的通道实例，允许在运行时扩展系统功能。
     *
     * @param name 通道名称
     * @param channel 通道实例
     */
    public void registerChannel(String name, Channel channel) {
        channels.put(name, channel);
    }

    /**
     * 取消注册通道
     *
     * 从系统中移除指定名称的通道注册信息。
     *
     * @param name 要取消注册的通道名称
     */
    public void unregisterChannel(String name) {
        Channel channel = channels.remove(name);
        if (channel instanceof PluginChannel pluginChannel) {
            try { pluginChannel.close(); } catch (Exception e) { logger.warn("Failed to close unregistered channel", Map.of("channel", name)); }
        } else if (channel != null) try { channel.stop(); } catch (Exception e) { logger.warn("Failed to stop unregistered channel", Map.of("channel", name)); }
        channelPlugins.remove(name);
        channelMetadata.remove(name);
        channelSchemas.remove(name);
    }

    /**
     * 重新加载指定通道的配置，使其立即生效而无需重启程序。
     *
     * 流程：停止旧通道 → 根据最新配置重新初始化 → 若已启用则重新启动。
     * 若通道不存在于当前注册表中且配置为启用，则直接创建并启动。
     *
     * @param channelName 已由插件发现的 channel ID
     */
    public void reloadChannel(String channelName) {
        logger.info("Reloading channel", Map.of("channel", channelName));
        Channel channel = channels.get(channelName);
        if (channel == null) { logger.warn("Unknown channel", Map.of("channel", channelName)); return; }
        try { if (channel instanceof PluginChannel pluginChannel) pluginChannel.close(); else channel.stop(); } catch (Exception e) {
            logger.warn("Error stopping channel during reload", Map.of("channel", channelName, "error", e.getMessage()));
        }
        if (config.getChannels().isEnabled(channelName)) {
            startChannel(channelName, channel);
            startDispatcherIfNeeded(channelName);
        }
    }

    /** Changes the channel switch. */
    public boolean setChannelEnabled(String channelName, boolean enabled) {
        Channel channel = channels.get(channelName);
        if (channel == null) return false;
        boolean wasEnabled = config.getChannels().isEnabled(channelName);
        config.getChannels().setEnabled(channelName, enabled);
        if (enabled) {
            startChannel(channelName, channel);
            if (dispatchRunning && !wasEnabled) {
                startDispatcherIfNeeded(channelName);
            }
        } else {
            try { if (channel instanceof PluginChannel pluginChannel) pluginChannel.close(); else channel.stop(); } catch (Exception e) { logger.warn("Failed to stop channel", Map.of("channel", channelName)); }
        }
        return true;
    }

    /** Updates channel settings and restarts the adapter so the plugin sees them immediately. */
    public boolean updateChannelSettings(String channelName, Map<String, Object> settings) {
        Channel channel = channels.get(channelName);
        if (channel == null) return false;
        validateClosedSetSettings(channelName, settings);
        config.getChannels().updateSettings(channelName, settings);
        if (channel instanceof PluginChannel pluginChannel) {
            pluginChannel.updateSettings(settings);
            try { pluginChannel.close(); } catch (Exception e) {
                logger.warn("Failed to stop channel before settings reload", Map.of("channel", channelName));
            }
            if (config.getChannels().isEnabled(channelName)) startChannel(channelName, channel);
        }
        return true;
    }

    /**
     * 渠道设置闭集校验（FR-CH-R02/R04）：非法取值直接拒绝，绝不静默放宽。
     * 保存失败时配置文件保持不变。REST 与 ChannelManager 共用。
     */
    public static void validateClosedSetSettings(String channelName, Map<String, Object> settings) {
        if (settings == null) return;
        for (String key : new String[]{"dmPolicy", "groupPolicy", "contextVisibility"}) {
            Object value = settings.get(key);
            if (value == null) continue;
            String text = String.valueOf(value).trim().toLowerCase();
            Set<String> allowed = switch (key) {
                case "dmPolicy" -> Set.of("pairing", "allow", "deny");
                case "groupPolicy" -> Set.of("allowlist", "open");
                default -> ChannelContextRedactor.VALID_VALUES;
            };
            if (!allowed.contains(text)) {
                throw new IllegalArgumentException(
                        "渠道 " + channelName + " 的 " + key + " 取值非法: " + text
                                + "（允许值: " + allowed + "）");
            }
        }
    }

    /**
     * 向特定通道发送消息
     *
     * 直接向指定的通道发送消息，绕过正常的消息总线路由机制。
     * 主要用于系统内部的直接消息发送需求。
     *
     * @param channelName 目标通道名称
     * @param chatId 聊天ID
     * @param content 消息内容
     * @throws Exception 如果通道不存在或发送失败
     */
    public void sendToChannel(String channelName, String chatId, String content) throws Exception {
        Channel channel = channels.get(channelName);
        if (channel == null) {
            throw new IllegalArgumentException("Channel " + channelName + " not found");
        }

        OutboundMessage msg = new OutboundMessage(channelName, chatId, content);
        channel.send(msg);
    }
}
