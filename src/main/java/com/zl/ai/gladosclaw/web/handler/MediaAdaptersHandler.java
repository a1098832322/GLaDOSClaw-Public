package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.media.*;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Routed beneath ModelsHandler after its authentication check. Import/preview never generate. */
public final class MediaAdaptersHandler {
    public static final String PATH = "/api/models/media-adapters";
    private final Config config;
    private final MediaAdapterCatalog catalog;
    public MediaAdaptersHandler(Config config, MediaAdapterCatalog catalog) { this.config = config; this.catalog = catalog; }

    public void handle(HttpExchange exchange, String cors) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (PATH.equals(path)) {
                if ("GET".equals(method)) {
                    var payload = WebUtils.MAPPER.createObjectNode();
                    payload.set("packages", WebUtils.MAPPER.valueToTree(catalog.list()));
                    WebUtils.sendJson(exchange, 200, payload, cors); return;
                }
                if ("POST".equals(method)) {
                    JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                    var pack = WebUtils.MAPPER.treeToValue(body.has("package") ? body.get("package") : body, MediaAdapterPack.class);
                    catalog.save(pack);
                    WebUtils.saveConfig(config, GladosClawLogger.getLogger("web"));
                    WebUtils.sendJson(exchange, 201, WebUtils.successJson("适配包已导入；未发起生成请求"), cors); return;
                }
            } else if ((PATH + "/validate").equals(path) && "POST".equals(method)) {
                JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                var pack = WebUtils.MAPPER.treeToValue(body.has("package") ? body.get("package") : body, MediaAdapterPack.class);
                MediaAdapterCatalog.validate(pack, false);
                ObjectNode payload = WebUtils.MAPPER.createObjectNode(); payload.put("ok", true); payload.put("networkSent", false);
                payload.set("package", WebUtils.MAPPER.valueToTree(pack));
                if (body.has("input")) {
                    String operation = body.path("operation").asText(pack.getOperations().keySet().iterator().next());
                    var binding = new MediaAdapterBinding(); binding.setId(pack.getId()); binding.setOperation(operation); binding.setSnapshot(pack);
                    var model = new com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition(); model.setModel(body.path("model").asText("preview-model")); model.setMediaAdapter(binding);
                    payload.set("preview", new MediaAdapterRuntime().preview((ObjectNode) body.get("input"), model, new com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig()));
                }
                WebUtils.sendJson(exchange, 200, payload, cors); return;
            } else if (path.startsWith(PATH + "/")) {
                String id = URLDecoder.decode(path.substring(PATH.length() + 1), StandardCharsets.UTF_8);
                if ("GET".equals(method)) { WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(catalog.get(id)), cors); return; }
                if ("DELETE".equals(method)) {
                    if (catalog.builtin(id)) throw new IllegalArgumentException("内置适配包不可删除");
                    boolean used = config.getModels().getDefinitions().values().stream().anyMatch(m -> m.getMediaAdapter() != null && id.equals(m.getMediaAdapter().getId()));
                    used |= config.getProviders().getProviderNames().stream().anyMatch(p -> id.equals(config.getProviders().getByName(p).getMediaAdapterId()));
                    if (used) throw new IllegalArgumentException("适配包仍被模型或供应商引用，请先解除绑定");
                    if (config.getModels().getAdapterPackages().remove(id) == null) throw new IllegalArgumentException("找不到可删除的适配包");
                    WebUtils.saveConfig(config, GladosClawLogger.getLogger("web"));
                    WebUtils.sendJson(exchange, 200, WebUtils.successJson("适配包已删除"), cors); return;
                }
            }
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), cors);
        } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("适配包配置无效：" + e.getMessage()), cors);
        }
    }
}
