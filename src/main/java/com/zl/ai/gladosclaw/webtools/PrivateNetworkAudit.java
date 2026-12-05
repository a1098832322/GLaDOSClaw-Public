package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内网访问审计日志（需求 §10.4.8）。
 *
 * <p>以 JSON Lines 追加到 {@code <dataDir>/webtools-audit.log}。只记录元数据：
 * 时间、描述符 id、目标 host:port、地址类型、选择项、响应字节数、是否首次确认。
 * <b>绝不记录响应体与密钥</b>。</p>
 *
 * <p>审计失败只记 warn，不阻断业务。</p>
 */
public class PrivateNetworkAudit {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webtools");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path logFile;

    public PrivateNetworkAudit(Path dataDir) {
        this.logFile = dataDir == null ? null : dataDir.resolve("webtools-audit.log");
    }

    /**
     * 记录一次内网访问确认。
     */
    public void recordConfirmation(String descriptorId,
                                   PrivateNetworkPolicy.Assessment assessment,
                                   boolean always,
                                   boolean aiGenerated) {
        Map<String, Object> event = baseEvent("CONFIRM");
        event.put("descriptorId", descriptorId);
        if (assessment != null) {
            event.put("host", assessment.host());
            event.put("hostPort", assessment.hostPort());
            event.put("addressType", assessment.type() == null
                    ? null : assessment.type().name());
            event.put("displayAddress", assessment.displayAddress());
        }
        event.put("choice", always ? "ALWAYS" : "ONCE");
        event.put("aiGenerated", aiGenerated);
        append(event);
    }

    /**
     * 记录一次内网请求（不记录响应体）。
     */
    public void recordPrivateRequest(String descriptorId, String hostPort,
                                     int responseBytes, boolean firstTime) {
        Map<String, Object> event = baseEvent("PRIVATE_REQUEST");
        event.put("descriptorId", descriptorId);
        event.put("hostPort", hostPort);
        event.put("responseBytes", responseBytes);
        event.put("firstTime", firstTime);
        append(event);
    }

    /**
     * 记录一次白名单新增（host 或 cidr）。
     */
    public void recordAdd(String kind, String entry) {
        Map<String, Object> event = baseEvent("ADD");
        event.put("kind", kind);
        event.put("entry", entry);
        if ("host".equals(kind)) {
            event.put("hostPort", entry);
        }
        append(event);
    }

    /**
     * 记录一次白名单移除（host 或 cidr）。
     */
    public void recordRemove(String kind, String entry) {
        Map<String, Object> event = baseEvent("REVOKE");
        event.put("kind", kind);
        event.put("entry", entry);
        if ("host".equals(kind)) {
            event.put("hostPort", entry);
        }
        append(event);
    }

    /**
     * 记录一次白名单撤销（兼容旧调用：按 host 处理）。
     */
    public void recordRevoke(String hostPort) {
        recordRemove("host", hostPort);
    }

    /**
     * 读取最近 {@code limit} 条审计事件（最新在前），供 REST 展示。
     */
    public List<Map<String, Object>> readRecent(int limit) {
        if (logFile == null || limit <= 0 || !Files.exists(logFile)) {
            return List.of();
        }
        List<Map<String, Object>> events = new ArrayList<>();
        try {
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0 && events.size() < limit; i--) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> event = MAPPER.readValue(line, Map.class);
                    events.add(event);
                } catch (Exception ignored) {
                    // 单行损坏不影响其余审计读取
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to read webtools audit log",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage()));
            return List.of();
        }
        return events;
    }

    private Map<String, Object> baseEvent(String type) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("timestamp", Instant.now().toString());
        event.put("type", type);
        return event;
    }

    private synchronized void append(Map<String, Object> event) {
        if (logFile == null) {
            return;
        }
        try {
            Path parent = logFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = MAPPER.writeValueAsString(event) + System.lineSeparator();
            Files.writeString(logFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            logger.warn("Failed to append webtools audit log",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName()
                            : e.getMessage()));
        }
    }
}
