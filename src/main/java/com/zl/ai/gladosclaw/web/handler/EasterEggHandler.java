package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.cli.StillAlivePlayer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/**
 * 彩蛋 API（{@code /api/easter-egg}）—— 为 Web 控制台全屏 overlay 提供数据与音频。
 *
 * <ul>
 *   <li>{@code GET /api/easter-egg/data}  → 歌词时间轴 + ASCII 图案 + 帧元数据 +
 *       Web 视觉目录（十幅 SVG 素材与 20 条 FRAME 语义映射）。
 *       歌词/时间轴来自 {@link StillAlivePlayer}，与 CLI 彩蛋完全一致；视觉目录来自
 *       {@link EasterEggVisualCatalog}，仅服务 Web 表现层；</li>
 *   <li>{@code GET|HEAD /api/easter-egg/audio} → 流式返回受控目录内的
 *       {@code still-alive.mp3}，不存在返回 404（音频不随发行包分发）。</li>
 * </ul>
 *
 * <p>数据与音频均无敏感信息，与静态资源同级，不要求会话认证（认证接入另行授权）。
 * 音频仅读取固定文件名 {@code still-alive.mp3}，路径由 {@link StillAlivePlayer#findAudioIn(Path)}
 * 白名单式解析并拒绝越界符号链接，不接受请求参数，杜绝路径穿越；以流式读取替代
 * {@code Files.readAllBytes()}，并对异常大文件设置大小边界。</p>
 */
public class EasterEggHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    static final String API = "/api/easter-egg";

    /** 音频文件大小上限（64MB，远超正常 mp3，用于拒绝异常大文件）。 */
    static final long MAX_AUDIO_BYTES = 64L * 1024 * 1024;

    private final Config config;
    private final Path audioDir;

    /** 使用默认受控目录（~/.glados/workspace/easter-egg）。 */
    public EasterEggHandler(Config config) {
        this(config, Paths.get(System.getProperty("user.home"),
                ".glados", "workspace", "easter-egg"));
    }

    /** 注入受控目录，供测试构造确定性的音频存在/缺失场景。 */
    public EasterEggHandler(Config config, Path audioDir) {
        this.config = config;
        this.audioDir = audioDir;
    }

    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();

        try {
            if (path.equals(API + "/data")) {
                if (!"GET".equals(method)) {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("仅支持 GET"), cors);
                    return;
                }
                handleData(exchange, cors);
            } else if (path.equals(API + "/audio")) {
                handleAudio(exchange, method, cors);
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), cors);
            }
        } catch (Exception e) {
            logger.error("Easter egg API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    /** 下发歌词时间轴、ASCII 图案、帧元数据与 Web 视觉目录。 */
    private void handleData(HttpExchange exchange, String cors) throws IOException {
        WebUtils.sendJson(exchange, 200, buildDataNode(), cors);
    }

    /**
     * 构建彩蛋数据 JSON（歌词时间轴 + ASCII 图案 + 帧元数据 + Web 视觉目录）。
     *
     * <p>抽为静态方法，供浏览器测试夹具同步测试复用，保证「真实公共素材」夹具与
     * 线上接口同一来源、永不漂移。</p>
     */
    static ObjectNode buildDataNode() {
        ObjectNode root = WebUtils.MAPPER.createObjectNode();
        root.put("schemaVersion", StillAlivePlayer.schemaVersion());
        root.put("clockBasis", StillAlivePlayer.clockBasis());
        root.put("trackProfile", StillAlivePlayer.trackProfile());
        root.put("cols", StillAlivePlayer.asciiFrameCols());

        ArrayNode timeline = root.putArray("timeline");
        for (StillAlivePlayer.TimelineCue cue : StillAlivePlayer.timeline()) {
            ObjectNode c = timeline.addObject();
            c.put("text", cue.getText());
            c.put("timeMs", cue.getTimeMs());
            c.put("interval", cue.getInterval());
            c.put("mode", cue.getMode());
            c.put("type", cue.getType().name());
        }

        ArrayNode ascii = root.putArray("ascii");
        for (String[] frame : StillAlivePlayer.asciiFrames()) {
            ArrayNode f = ascii.addArray();
            for (String line : frame) {
                f.add(line);
            }
        }

        ArrayNode frames = root.putArray("frames");
        for (StillAlivePlayer.AsciiFrame frame : StillAlivePlayer.frames()) {
            ObjectNode f = frames.addObject();
            f.put("id", frame.getId());
            f.put("name", frame.getName());
            f.put("rows", frame.rows());
            f.put("cols", frame.cols());
            ArrayNode ink = f.putArray("inkBounds");
            for (int v : frame.inkBounds()) {
                ink.add(v);
            }
            f.put("targetAspectRatio", frame.targetAspectRatio());
            f.put("aspectTolerance", frame.aspectTolerance());
            f.put("description", frame.description());
        }

        appendVisualCatalog(root);

        return root;
    }

    /**
     * 追加 Web 视觉目录（十幅 SVG 素材 + 20 条 FRAME 语义映射）。旧字段
     * {@code schemaVersion/clockBasis/timeline/ascii/frames} 全部保留，向后兼容。
     */
    private static void appendVisualCatalog(ObjectNode root) {
        root.put("visualSchemaVersion", EasterEggVisualCatalog.visualSchemaVersion());
        root.put("visualClockBasis", EasterEggVisualCatalog.CLOCK_BASIS);

        ArrayNode visualFrames = root.putArray("visualFrames");
        for (EasterEggVisualCatalog.VisualFrame vf : EasterEggVisualCatalog.visualFrames()) {
            ObjectNode f = visualFrames.addObject();
            f.put("artId", vf.artId());
            f.put("defaultSourceFrameIndex", vf.defaultSourceFrameIndex());
            f.put("name", vf.name());
            f.put("svgPath", vf.svgPath());
            ArrayNode viewBox = f.putArray("viewBox");
            for (int v : vf.viewBox()) {
                viewBox.add(v);
            }
            ArrayNode artBounds = f.putArray("artBounds");
            for (int v : vf.artBounds()) {
                artBounds.add(v);
            }
            f.put("description", vf.description());
            f.put("assetVersion", vf.assetVersion());
        }

        ArrayNode visualCues = root.putArray("visualCues");
        for (EasterEggVisualCatalog.VisualCue vc : EasterEggVisualCatalog.visualCues()) {
            ObjectNode c = visualCues.addObject();
            c.put("cueKey", vc.cueKey());
            c.put("timeMs", vc.timeMs());
            c.put("sourceFrameIndex", vc.sourceFrameIndex());
            c.put("artId", vc.artId());
            c.put("semanticOverride", vc.semanticOverride());
        }
    }

    /** 流式返回受控目录内的本地音频；不存在时返回 404；支持单范围 Range 与 HEAD。 */
    private void handleAudio(HttpExchange exchange, String method, String cors) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("仅支持 GET/HEAD"), cors);
            return;
        }

        Path mp3 = StillAlivePlayer.findAudioIn(audioDir);
        if (mp3 == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未检测到本地音频"), cors);
            return;
        }

        long size;
        try {
            size = Files.size(mp3);
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未检测到本地音频"), cors);
            return;
        }
        if (size > MAX_AUDIO_BYTES) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("音频文件过大"), cors);
            return;
        }

        // 单范围 Range：bytes=start-end（不解析多范围，避免歧义与复杂度）。
        String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String first = spec.substring(0, dash).trim();
                String last = dash + 1 < spec.length() ? spec.substring(dash + 1).trim() : "";
                try {
                    if (first.isEmpty()) {
                        // 后缀范围 bytes=-N：返回最后 N 字节
                        long suffix = Long.parseLong(last);
                        if (suffix <= 0) {
                            sendRangeNotSatisfiable(exchange, size, cors);
                            return;
                        }
                        start = Math.max(0, size - suffix);
                    } else {
                        start = Long.parseLong(first);
                        end = last.isEmpty() ? size - 1 : Long.parseLong(last);
                        if (start >= size || start > end) {
                            sendRangeNotSatisfiable(exchange, size, cors);
                            return;
                        }
                        end = Math.min(end, size - 1);
                    }
                    partial = true;
                } catch (NumberFormatException e) {
                    // 非法 Range 头按无 Range 处理（返回完整 200）
                    partial = false;
                    start = 0;
                    end = size - 1;
                }
            }
        }

        long contentLength = end - start + 1;
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, "audio/mpeg");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, WebUtils.HEADER_NO_CACHE);
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        if (cors != null && !cors.isBlank()) {
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, cors);
        }
        WebUtils.applySecurityHeaders(exchange);

        int status = partial ? 206 : 200;
        if (partial) {
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + start + "-" + end + "/" + size);
        }

        if ("HEAD".equals(method)) {
            // HEAD：只回响应头，不回 body（Content-Length 与 GET 一致）。
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(contentLength));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }

        exchange.sendResponseHeaders(status, contentLength);

        try (InputStream in = Files.newInputStream(mp3);
             OutputStream out = exchange.getResponseBody()) {
            long skipped = 0;
            while (skipped < start) {
                long n = in.skip(start - skipped);
                if (n <= 0) {
                    break;
                }
                skipped += n;
            }
            byte[] buffer = new byte[8192];
            long remaining = contentLength;
            int read;
            while (remaining > 0 && (read = in.read(buffer, 0,
                    (int) Math.min(buffer.length, remaining))) != -1) {
                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    private void sendRangeNotSatisfiable(HttpExchange exchange, long size, String cors) throws IOException {
        exchange.getResponseHeaders().set("Content-Range", "bytes */" + size);
        WebUtils.sendJson(exchange, 416, WebUtils.errorJson("请求的字节范围不可满足"), cors);
    }
}
