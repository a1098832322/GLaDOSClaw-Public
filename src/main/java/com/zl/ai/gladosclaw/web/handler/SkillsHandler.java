package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.skills.SkillInfo;
import com.zl.ai.gladosclaw.skills.SkillPackageImporter;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 处理技能管理 API（/api/skills）。
 */
@RequiredArgsConstructor
public class SkillsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** POST /api/skills/import：导入本地技能压缩包（Base64 传输）。 */
    private static final String IMPORT_PATH = WebUtils.API_SKILLS + "/import";

    /** 单个技能包压缩后大小上限（Base64 包装前）；解压上限由导入器控制。 */
    private static final long MAX_ARCHIVE_BYTES = 60L * 1024 * 1024;

    private final Config config;
    private final SkillsLoader skillsLoader;
    private final SecurityMiddleware security;
    private final SkillPackageImporter importer = new SkillPackageImporter();

    /**
     * 构造 SkillsHandler，注入全局配置、技能加载器与安全中间件。
     */

    /**
     * 入口路由：预检通过后，按路径分发列表或内容读取。
     * 技能名使用 URL 解码处理。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (IMPORT_PATH.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleImport(exchange, corsOrigin);
                return;
            }

            if (WebUtils.API_SKILLS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                List<SkillInfo> skills = skillsLoader.listSkills();
                ArrayNode result = WebUtils.MAPPER.createArrayNode();
                for (SkillInfo skill : skills) {
                    ObjectNode skillNode = WebUtils.MAPPER.createObjectNode();
                    skillNode.put("name", skill.getName());
                    skillNode.put("description", skill.getDescription() != null ? skill.getDescription() : "");
                    skillNode.put("source", skill.getSource());
                    skillNode.put("path", skill.getPath());
                    result.add(skillNode);
                }
                WebUtils.sendJson(exchange, 200, result, corsOrigin);

            } else if (path.startsWith(WebUtils.API_SKILLS + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String name = URLDecoder.decode(
                        path.substring(WebUtils.API_SKILLS.length() + 1), StandardCharsets.UTF_8);
                if (!WebUtils.isValidIdentifier(name)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Invalid skill name"), corsOrigin);
                    return;
                }
                String content = skillsLoader.loadSkill(name);
                if (content != null) {
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("name", name);
                    result.put("content", content);
                    WebUtils.sendJson(exchange, 200, result, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Skill not found"), corsOrigin);
                }

            } else if (path.startsWith(WebUtils.API_SKILLS + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_DELETE.equals(method)) {

                String name = URLDecoder.decode(
                        path.substring(WebUtils.API_SKILLS.length() + 1), StandardCharsets.UTF_8);
                if (!WebUtils.isValidIdentifier(name)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Invalid skill name"), corsOrigin);
                    return;
                }

                if (skillsLoader.deleteWorkspaceSkill(name)) {
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("success", true);
                    WebUtils.sendJson(exchange, 200, result, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Skill not found or not a workspace skill"), corsOrigin);
                }

            } else if (path.startsWith(WebUtils.API_SKILLS + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {

                String name = URLDecoder.decode(
                        path.substring(WebUtils.API_SKILLS.length() + 1), StandardCharsets.UTF_8);
                if (!WebUtils.isValidIdentifier(name)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Invalid skill name"), corsOrigin);
                    return;
                }
                String body = WebUtils.readRequestBodyLimited(exchange);
                JsonNode bodyJson = WebUtils.MAPPER.readTree(body);
                String content = bodyJson.has("content") ? bodyJson.get("content").asText() : null;

                if (content == null) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Missing content"), corsOrigin);
                } else if (skillsLoader.saveWorkspaceSkill(name, content)) {
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("success", true);
                    WebUtils.sendJson(exchange, 200, result, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Failed to save skill"), corsOrigin);
                }

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Skills API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 导入本地技能压缩包。
     *
     * <p>请求体：{@code {filename, data(base64 或 data URI), dryRun, policy}}。
     * {@code dryRun=true} 只解压到临时目录做结构识别与冲突判断，供前端确认；
     * 正式导入时按 {@code policy}（rename/overwrite/skip）处理同名技能。</p>
     */
    private void handleImport(HttpExchange exchange, String corsOrigin) throws IOException {
        String body;
        try {
            body = WebUtils.readRequestBody(exchange, WebUtils.MAX_UPLOAD_BODY_SIZE);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
            return;
        }
        JsonNode json;
        try {
            json = WebUtils.MAPPER.readTree(body);
        } catch (Exception invalid) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求格式不正确，缺少压缩包内容"), corsOrigin);
            return;
        }
        String data = json.path("data").asText("");
        String filename = json.path("filename").asText("");
        boolean dryRun = json.path("dryRun").asBoolean(false);
        String policy = json.path("policy").asText("");
        if (data.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("缺少压缩包内容"), corsOrigin);
            return;
        }
        int comma = data.indexOf(',');
        if (data.startsWith("data:") && comma > 0) data = data.substring(comma + 1);
        if (data.length() * 3L / 4 > MAX_ARCHIVE_BYTES) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("技能包超过 60MB，请拆分后再导入"), corsOrigin);
            return;
        }
        byte[] archive;
        try {
            archive = Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException invalid) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("技能包内容不是有效的 Base64"), corsOrigin);
            return;
        }
        if (archive.length > MAX_ARCHIVE_BYTES) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("技能包超过 60MB，请拆分后再导入"), corsOrigin);
            return;
        }
        Path root = skillsLoader.workspaceSkillsPath();
        try {
            if (dryRun) {
                SkillPackageImporter.Preview preview = importer.preview(archive, filename, root);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("ok", true);
                result.put("dryRun", true);
                ArrayNode skills = result.putArray("skills");
                for (SkillPackageImporter.Skill skill : preview.skills()) {
                    ObjectNode node = skills.addObject();
                    node.put("name", skill.name());
                    node.put("source", skill.source());
                    node.put("description", skill.description());
                    node.put("files", skill.files());
                    node.put("conflict", skill.conflict());
                    node.put("note", skill.note());
                }
                ArrayNode warnings = result.putArray("warnings");
                preview.warnings().forEach(warnings::add);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);
            } else {
                SkillPackageImporter.Result imported =
                        importer.install(archive, filename, root, SkillPackageImporter.Policy.parse(policy));
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("ok", true);
                result.put("dryRun", false);
                ArrayNode installed = result.putArray("installed");
                for (SkillPackageImporter.Installed item : imported.installed()) {
                    ObjectNode node = installed.addObject();
                    node.put("name", item.name());
                    node.put("source", item.source());
                    node.put("replaced", item.replaced());
                    node.put("files", item.files());
                }
                ArrayNode skipped = result.putArray("skipped");
                imported.skipped().forEach(skipped::add);
                ArrayNode warnings = result.putArray("warnings");
                imported.warnings().forEach(warnings::add);
                WebUtils.sendJson(exchange, 200, result, corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            String message = e.getMessage() == null || e.getMessage().isBlank() ? "技能包无法识别" : e.getMessage();
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(message), corsOrigin);
        } catch (IOException e) {
            String message = e.getMessage() == null || e.getMessage().isBlank() ? "技能包导入失败" : e.getMessage();
            logger.warn("Skill package import failed", Map.of(
                    "file", filename.isBlank() ? "unknown" : filename,
                    "dryRun", String.valueOf(dryRun),
                    "error", message));
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(message), corsOrigin);
        }
    }
}
