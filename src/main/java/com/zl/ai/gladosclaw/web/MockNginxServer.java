package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 模拟 Nginx 服务器 - 用于 Skill Marketplace Registry
 * <p>
 * 在独立端口上运行，模拟远程技能市场服务器。
 * 提供 registry.json 文件的访问服务。
 */
public class MockNginxServer {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("mock-nginx");

    private final int port;
    private final String workspacePath;
    private HttpServer server;

    public MockNginxServer(int port, String workspacePath) {
        this.port = port;
        this.workspacePath = workspacePath;
    }

    /**
     * 启动模拟 Nginx 服务器
     */
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));

        // 注册处理器
        server.createContext("/api/skill-marketplace/registry", new RegistryHandler());
        server.createContext("/skills/", new StaticFileHandler());
        server.createContext("/", new RootHandler());

        server.start();
        logger.info("Mock Nginx Server started", Map.of(
                "port", port,
                "workspace", workspacePath,
                "registry_url", "http://localhost:" + port + "/api/skill-marketplace/registry",
                "skills_url", "http://localhost:" + port + "/skills/{skill-name}.zip"
        ));
    }

    /**
     * 停止服务器
     */
    public void stop() {
        if (server != null) {
            server.stop(2);
            logger.info("Mock Nginx Server stopped");
        }
    }

    /**
     * Registry 处理器 - 提供 registry.json
     */
    private class RegistryHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            
            // 只支持 GET 和 OPTIONS（CORS预检）
            if ("OPTIONS".equals(method)) {
                handleCorsPreflight(exchange);
                return;
            }

            if (!"GET".equals(method)) {
                sendErrorResponse(exchange, 405, "Method not allowed");
                return;
            }

            try {
                // 读取 registry.json 文件
                Path registryPath = Paths.get(workspacePath, "registry.json");
                
                if (!Files.exists(registryPath)) {
                    sendErrorResponse(exchange, 404, "registry.json not found");
                    return;
                }

                String jsonContent = Files.readString(registryPath);
                byte[] responseBytes = jsonContent.getBytes(StandardCharsets.UTF_8);

                // 设置响应头
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, OPTIONS");
                exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization");
                exchange.getResponseHeaders().set("Cache-Control", "no-cache");

                // 发送响应
                exchange.sendResponseHeaders(200, responseBytes.length);
                exchange.getResponseBody().write(responseBytes);
                exchange.getResponseBody().close();

                logger.debug("Served registry", Map.of(
                        "client", exchange.getRemoteAddress().toString(),
                        "size", responseBytes.length
                ));

            } catch (Exception e) {
                logger.error("Failed to serve registry", Map.of("error", e.getMessage()));
                sendErrorResponse(exchange, 500, "Internal server error");
            }
        }
    }

    /**
     * 根路径处理器 - 返回欢迎信息
     */
    private class RootHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            
            if ("OPTIONS".equals(method)) {
                handleCorsPreflight(exchange);
                return;
            }

            if (!"GET".equals(method)) {
                sendErrorResponse(exchange, 405, "Method not allowed");
                return;
            }

            String html = "<html><body>" +
                    "<h1>Mock Nginx Server - Skill Marketplace</h1>" +
                    "<p>This is a simulated Nginx server for testing skill marketplace.</p>" +
                    "<h2>Available Endpoints:</h2>" +
                    "<ul>" +
                    "<li><code>/api/skill-marketplace/registry</code> - Skill registry metadata</li>" +
                    "<li><code>/skills/{skill-name}.zip</code> - Download skill packages</li>" +
                    "</ul>" +
                    "</body></html>";
            
            byte[] responseBytes = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.sendResponseHeaders(200, responseBytes.length);
            exchange.getResponseBody().write(responseBytes);
            exchange.getResponseBody().close();
        }
    }

    /**
     * 静态文件处理器 - 提供 skills ZIP 包下载
     * 映射规则：/skills/{filename} -> workspace/skills/{filename}
     */
    private class StaticFileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            
            if ("OPTIONS".equals(method)) {
                handleCorsPreflight(exchange);
                return;
            }

            if (!"GET".equals(method)) {
                sendErrorResponse(exchange, 405, "Method not allowed");
                return;
            }

            try {
                String path = exchange.getRequestURI().getPath();
                
                // 安全检查：防止路径遍历攻击
                if (path.contains("..") || path.contains("\\") ) {
                    sendErrorResponse(exchange, 403, "Forbidden");
                    return;
                }

                // 映射到 workspace/skills 目录
                Path skillsDir = Paths.get(workspacePath, "skills");
                
                // 从路径中提取文件名（例如：/skills/xlsx.zip -> xlsx.zip）
                String relativePath = path.substring("/skills/".length());
                Path filePath = skillsDir.resolve(relativePath).normalize();

                // 确保文件在 skills 目录内
                if (!filePath.startsWith(skillsDir)) {
                    sendErrorResponse(exchange, 403, "Forbidden");
                    return;
                }

                if (!Files.exists(filePath)) {
                    logger.warn("Skill file not found", Map.of(
                            "requested", path,
                            "resolved", filePath.toString()
                    ));
                    sendErrorResponse(exchange, 404, "File not found: " + relativePath);
                    return;
                }

                // 读取文件内容
                byte[] fileContent = Files.readAllBytes(filePath);

                // 设置响应头
                String contentType = getContentType(filePath.toString());
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(fileContent.length));
                exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
                
                // 设置 Content-Disposition 为附件下载
                String fileName = filePath.getFileName().toString();
                exchange.getResponseHeaders().set("Content-Disposition", 
                        "attachment; filename=\"" + fileName + "\"");

                // 发送响应
                exchange.sendResponseHeaders(200, fileContent.length);
                exchange.getResponseBody().write(fileContent);
                exchange.getResponseBody().close();

                logger.info("Served skill file", Map.of(
                        "path", path,
                        "file", filePath.toString(),
                        "size", fileContent.length
                ));

            } catch (Exception e) {
                logger.error("Failed to serve file", Map.of("error", e.getMessage()));
                sendErrorResponse(exchange, 500, "Internal server error");
            }
        }
    }

    /**
     * 处理 CORS 预检请求
     */
    private void handleCorsPreflight(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization");
        exchange.getResponseHeaders().set("Access-Control-Max-Age", "86400");
        
        exchange.sendResponseHeaders(204, -1);
        exchange.getResponseBody().close();
    }

    /**
     * 发送错误响应
     */
    private void sendErrorResponse(HttpExchange exchange, int statusCode, String message) throws IOException {
        String response = "{\"error\": \"" + message + "\"}";
        byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(statusCode, responseBytes.length);
        exchange.getResponseBody().write(responseBytes);
        exchange.getResponseBody().close();
    }

    /**
     * 根据文件扩展名获取 Content-Type
     */
    private String getContentType(String fileName) {
        if (fileName.endsWith(".json")) {
            return "application/json";
        } else if (fileName.endsWith(".zip")) {
            return "application/zip";
        } else if (fileName.endsWith(".md")) {
            return "text/markdown";
        } else if (fileName.endsWith(".txt")) {
            return "text/plain";
        } else {
            return "application/octet-stream";
        }
    }
}
