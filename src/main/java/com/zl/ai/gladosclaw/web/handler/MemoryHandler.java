package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.web.MemoryActorScope;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.team.TeamSessionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Memory/Dreaming status, diary and deterministic promotion endpoints. */
public final class MemoryHandler {
    private static final com.zl.ai.gladosclaw.logger.GladosClawLogger logger =
            com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("memory.handler");
    private final Config config;
    private final SecurityMiddleware security;
    private final AgentRuntime runtime;
    /** 团队会话归属；未接入时日记退化为单用户语义（与既有部署一致）。 */
    private final TeamSessionStore teamSessionStore;
    /** 记忆库允许的分类值（MX-09：非法 type 返回 400）。 */
    private static final List<String> LIBRARY_TYPES = List.of("short_term", "long_term", "archived");

    public MemoryHandler(Config config, SecurityMiddleware security, AgentRuntime runtime) {
        this(config, security, runtime, null);
    }

    public MemoryHandler(Config config, SecurityMiddleware security, AgentRuntime runtime,
                         TeamSessionStore teamSessionStore) {
        this.config = config;
        this.security = security;
        this.runtime = runtime;
        this.teamSessionStore = teamSessionStore;
    }

    /**
     * 当前请求的日记访问上下文（需求 §13.6）。
     *
     * <p>团队模式启用时必须能解析出 actor：身份不可用时不能退化成"看得到全部"，
     * 直接拒绝（fail closed）。未启用团队时策略为 ALLOW_ALL，actor 可以为空。</p>
     */
    private record DiaryContext(com.zl.ai.gladosclaw.memory.diary.DailyDiaryService service,
                                String actor) {
    }

    /** 构建当前 actor 的日记服务；身份缺失且需要隔离时返回 null（调用方应回 403）。 */
    private DiaryContext diaryContext(HttpExchange exchange) {
        var policy = TeamDiaryAccessPolicy.of(config, teamSessionStore);
        String actor = security.currentUsername(exchange);
        if (policy.enforcesIsolation()
                && com.zl.ai.gladosclaw.util.ActorScopes.normalize(actor) == null) {
            return null;
        }
        return new DiaryContext(runtime.createDailyDiaryService(actor, policy), actor);
    }

    /**
     * 读取 DREAMS.md 时使用的视图用户。
     *
     * <p>只有启用隔离时才按 actor 过滤日记分区：单用户部署里 {@code currentUsername}
     * 返回的 "owner" 会让旧的共享日记分区凭空消失，因此必须先确认策略要求隔离。</p>
     */
    private String diaryReadActor(HttpExchange exchange) {
        return TeamDiaryAccessPolicy.of(config, teamSessionStore).enforcesIsolation()
                ? security.currentUsername(exchange) : null;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String cors = config.getGateway().getCorsOrigin();
        MemoryStore store = runtime == null ? null : runtime.getMemoryStore();
        MemoryEvolver evolver = runtime == null ? null : runtime.getMemoryEvolver();
        if (store == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("memory service unavailable"), cors);
            return;
        }
        String path = exchange.getRequestURI().getPath();
        // 需求 §6.4 / §8.4：记忆 API 按 actor 隔离。隔离启用但身份不可解析时整体拒绝，
        // 绝不退化成"看得到全部"；未启用团队时行为与单用户部署完全一致。
        MemoryActorScope scope = MemoryActorScope.of(config, teamSessionStore,
                security.currentUsername(exchange));
        if (scope.failClosed()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), cors);
            return;
        }
        try {
            if (WebUtils.API_MEMORY.equals(path) && WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.set("stats", WebUtils.MAPPER.valueToTree(scope.enforced()
                        ? store.getStats(visibleEntries(store, scope)) : store.getStats()));
                // 需求 §4.1 P0：dreaming 的 entryCount/promotionCandidates/pendingReflections
                // 必须与 stats 同一套 actor 可见性重算，不得直接暴露全局统计。
                if (evolver != null) {
                    ObjectNode dreaming = WebUtils.MAPPER.valueToTree(evolver.statusSnapshot());
                    if (scope.enforced()) {
                        dreaming.put("entryCount", visibleEntries(store, scope).size());
                        dreaming.put("promotionCandidates",
                                scopedEntries(scope, store.getPromotionCandidates()).size());
                        var reflectionStore = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore(
                                config.getWorkspacePath());
                        dreaming.put("pendingReflections",
                                visibleReflectionCounts(reflectionStore, scope)
                                        .getOrDefault("pending", 0));
                    }
                    result.set("dreaming", dreaming);
                }
                // FR-DR-R09：真实的 cron 托管调度状态（nextRun/上次执行），不是布尔回显
                var scheduler = runtime.getDreamingScheduler();
                if (scheduler != null) {
                    result.set("schedule", WebUtils.MAPPER.valueToTree(scheduler.statusSnapshot()));
                }
                // FR-DR-R07：被排除摄入的会话（可审计）；隔离时只暴露自己可见的会话
                var excluded = store.getAdmissionPolicy().excludedReasons();
                ObjectNode excludedNode = result.putObject("excludedSessions");
                excluded.forEach((sessionKey, reason) -> {
                    if (scope.canSeeSession(sessionKey)) excludedNode.put(sessionKey, reason);
                });
                // FR-DR-R08：回填操作能力声明（三项操作均不直接修改 MEMORY.md）
                ObjectNode capabilities = result.putObject("capabilities");
                capabilities.put("backfill", true);
                capabilities.put("reset", true);
                capabilities.put("clearGrounded", true);
                result.put("diary", evolver == null ? "" : evolver.getDreamDiary().readFor(
                        diaryReadActor(exchange)));
                // DR-09：工作空间时区（留空表示由前端按浏览器时区显示并标明）
                result.put("timezone", config.getDreaming() == null ? "" : config.getDreaming().getTimezone());
                result.set("optimization", buildOptimizationSection(runtime, scope));
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            if ((WebUtils.API_MEMORY + "/diary").equals(path)
                    && WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("content", evolver == null ? "" : evolver.getDreamDiary().readFor(
                        diaryReadActor(exchange)));
                // 需求 §12.1：带 date 参数时同时返回结构化日记；不带参数保持旧契约
                if (runtime != null) {
                    DiaryContext context = diaryContext(exchange);
                    if (context == null) {
                        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), cors);
                        return;
                    }
                    var diaryService = context.service();
                    var diary = diaryService.diary(WebUtils.queryParam(exchange, "date"));
                    result.set("diary", diaryToJson(diary, diaryService.exclusions(),
                            diaryService.sourceAvailability(diary, context.actor())));
                    result.put("date", diary.getDate());
                }
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            // 需求 §12.1：对话日记（today / generate / exclusions / sources）
            if (path.startsWith(WebUtils.API_MEMORY + "/diary")) {
                if (handleDiary(exchange, path, runtime, cors)) return;
            }
            // 需求 §12.2：记忆库（短期/长期/已归档）与用户动作
            if (handleLibrary(exchange, path, store, runtime, scope, cors)) return;
            // 需求 §12.3：复盘与改进聚合（只读，不执行跨类型审批）
            if (handleReview(exchange, path, store, runtime, scope, cors)) return;
            // 需求 §6.3 / §11.3：反思候选
            if (handleReflections(exchange, path, store, runtime, scope, cors)) return;
            if ((WebUtils.API_MEMORY + "/candidates").equals(path)
                    && WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
                // DR-03：返回候选 + 分原因统计（来源待确认/召回不足/评分不足/已处理）
                List<MemoryEntry> visible = scope.enforced()
                        ? store.getPromotionCandidates().stream().filter(scope::canSee).toList()
                        : store.getPromotionCandidates();
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.set("items", candidatesArray(visible));
                result.set("stats", WebUtils.MAPPER.valueToTree(scope.enforced()
                        ? store.candidateStats(visible) : store.candidateStats()));
                WebUtils.sendJson(exchange, 200, result, cors);
                return;
            }
            if ((WebUtils.API_MEMORY + "/promote").equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                // 批量晋升作用于共享记忆库，是全局写操作：只允许可写他人数据的角色
                if (!scope.canModifyShared()) {
                    WebUtils.sendJson(exchange, 403,
                            WebUtils.errorJson("批量晋升影响共享记忆库，当前身份无权执行"), cors);
                    return;
                }
                if (runtime == null || evolver == null) {
                    WebUtils.sendJson(exchange, 503, WebUtils.errorJson("dreaming service unavailable"), cors);
                    return;
                }
                JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                int limit = body.path("limit").asInt(20);
                boolean apply = body.path("apply").asBoolean(false);
                // N-06：服务端版本锁——预览时的候选指纹随提交回传，写入前重算比对。
                String expectedFingerprint = body.path("expectedFingerprint").asText("");
                try {
                    MemoryEvolver.PromotionResult outcome =
                            runtime.promoteMemoryCandidates(limit, apply, expectedFingerprint);
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("status", outcome.status().name());
                    // 兼容字段语义修正：applied 只在真实落库时为 true（N-06）。
                    result.put("applied", outcome.status() == MemoryEvolver.PromotionStatus.APPLIED);
                    result.put("count", outcome.candidates().size());
                    result.set("items", candidatesArray(outcome.candidates()));
                    WebUtils.sendJson(exchange, 200, result, cors);
                } catch (RuntimeException e) {
                    // 写入失败显式 FAILED，不伪装成功。
                    ObjectNode failure = WebUtils.MAPPER.createObjectNode();
                    failure.put("error", e.getMessage() == null ? "manual promotion failed" : e.getMessage());
                    failure.put("status", "FAILED");
                    WebUtils.sendJson(exchange, 500, failure, cors);
                }
                return;
            }
            // FR-DR-R08：Grounded Backfill / Reset / Rollback / Clear Grounded
            if (path.startsWith(WebUtils.API_MEMORY + "/backfill")
                    && WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                // 回填/重置/回滚作用于整个共享记忆库，是全局写操作
                if (!scope.canModifyShared()) {
                    WebUtils.sendJson(exchange, 403,
                            WebUtils.errorJson("回填与重置影响共享记忆库，当前身份无权执行"), cors);
                    return;
                }
                handleBackfill(exchange, path, store, cors);
                return;
            }
            // DR-12：运行情况开关（启用/停用记忆整理），保存后热更新调度器
            if ((WebUtils.API_MEMORY + "/dreaming/enabled").equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                // 全局配置变更：隔离角色不得替所有人关掉记忆整理
                if (!scope.canModifyShared()) {
                    WebUtils.sendJson(exchange, 403,
                            WebUtils.errorJson("记忆整理是全局设置，当前身份无权修改"), cors);
                    return;
                }
                JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
                boolean enabled = body == null || body.path("enabled").asBoolean(true);
                if (config.getDreaming() == null) {
                    config.setDreaming(new com.zl.ai.gladosclaw.config.DreamingConfig());
                }
                var dreamingConfig = config.getDreaming();
                boolean previousEnabled = dreamingConfig.isEnabled();
                dreamingConfig.setEnabled(enabled);
                try {
                    WebUtils.saveConfigStrict(config, logger);
                } catch (Exception saveFailure) {
                    dreamingConfig.setEnabled(previousEnabled);
                    logger.warn("记忆整理配置保存失败，已回滚服务端状态",
                            Map.of("error", String.valueOf(saveFailure.getMessage())));
                    WebUtils.sendJson(exchange, 500, WebUtils.errorJson("保存记忆整理设置失败"), cors);
                    return;
                }
                var scheduler = runtime.getDreamingScheduler();
                if (scheduler != null) scheduler.refreshConfig(dreamingConfig);
                WebUtils.sendJson(exchange, 200,
                        WebUtils.successJson(enabled ? "已启用记忆整理" : "已停用记忆整理"), cors);
                return;
            }
            // MX-10：整理计划（frequency + timezone），只改计划不改启停/自动化档位
            if ((WebUtils.API_MEMORY + "/dreaming/schedule").equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                if (!scope.canModifyShared()) {
                    WebUtils.sendJson(exchange, 403,
                            WebUtils.errorJson("整理计划是全局设置，当前身份无权修改"), cors);
                    return;
                }
                handleDreamingSchedule(exchange, cors);
                return;
            }
            if ((WebUtils.API_MEMORY + "/clear-grounded").equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())) {
                if (!scope.canModifyShared()) {
                    WebUtils.sendJson(exchange, 403,
                            WebUtils.errorJson("清理影响共享记忆库，当前身份无权执行"), cors);
                    return;
                }
                var service = new com.zl.ai.gladosclaw.memory.GroundedBackfillService(store,
                        new com.zl.ai.gladosclaw.memory.DreamDiaryStore(config.getWorkspacePath()),
                        config.getWorkspacePath());
                // DR-10：返回真实计数，不再只发泛化成功消息
                Map<String, Object> result = service.clearGrounded();
                WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(result), cors);
                return;
            }
            // 需求 §5.3 / §11：记忆自动化只读状态与影子评估，绝不接受写入档位
            if (handleAutomation(exchange, path, store, scope, cors)) return;
            WebUtils.sendNotFound(exchange, cors);
        } catch (Exception e) {
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    // ==================== 记忆库与复盘聚合（需求 §12.2 / §12.3） ====================

    /**
     * 记忆库端点族。
     *
     * <ul>
     *   <li>{@code GET  /api/memory/library?type=short_term|long_term|archived}</li>
     *   <li>{@code POST /api/memory/candidates/{id}/confirm} — 确认保留（进入晋升流程）</li>
     *   <li>{@code PUT  /api/memory/candidates/{id}} — 编辑后保留</li>
     *   <li>{@code POST /api/memory/candidates/{id}/ignore} — 忽略</li>
     *   <li>{@code GET  /api/memory/entries/{id}/sources} — 来源追溯</li>
     * </ul>
     *
     * @return true 表示路径已被本方法处理
     */
    private boolean handleLibrary(HttpExchange exchange, String path, MemoryStore store,
                                  AgentRuntime runtime, MemoryActorScope scope, String cors) throws IOException {
        String method = exchange.getRequestMethod();
        if ((WebUtils.API_MEMORY + "/library").equals(path)
                && WebUtils.HTTP_METHOD_GET.equals(method)) {
            handleLibraryQuery(exchange, store, scope, cors);
            return true;
        }
        String candidatePrefix = WebUtils.API_MEMORY + "/candidates/";
        if (path.startsWith(candidatePrefix)) {
            String rest = path.substring(candidatePrefix.length());
            int slash = rest.indexOf('/');
            String id = java.net.URLDecoder.decode(
                    slash < 0 ? rest : rest.substring(0, slash),
                    java.nio.charset.StandardCharsets.UTF_8);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            if (id.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("候选 id 不能为空"), cors);
                return true;
            }
            // 隔离时对不可见条目一律 404：既不能读，也不能借编辑/确认/忽略探知其存在
            if (scope.enforced() && !scope.canSee(store.findEntry(id))) {
                WebUtils.sendJson(exchange, 404, notFound("候选"), cors);
                return true;
            }
            if (action.isEmpty() && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleCandidateEdit(exchange, store, id, cors);
                return true;
            }
            if (WebUtils.HTTP_METHOD_POST.equals(method) && "confirm".equals(action)) {
                handleCandidateConfirm(exchange, store, runtime, id, cors);
                return true;
            }
            if (WebUtils.HTTP_METHOD_POST.equals(method) && "ignore".equals(action)) {
                JsonNode body = readOptionalJson(exchange);
                String reason = body == null ? "" : body.path("reason").asText("");
                boolean updated = store.rejectEntry(id, reason);
                ObjectNode result = updated
                        ? WebUtils.successJson("已忽略该候选")
                        : WebUtils.errorJson("未找到该候选");
                result.put("status", updated ? "IGNORED" : "NOT_FOUND");
                WebUtils.sendJson(exchange, updated ? 200 : 404, result, cors);
                return true;
            }
            WebUtils.sendNotFound(exchange, cors);
            return true;
        }
        String entriesPrefix = WebUtils.API_MEMORY + "/entries/";
        if (path.startsWith(entriesPrefix) && path.endsWith("/sources")
                && WebUtils.HTTP_METHOD_GET.equals(method)) {
            String id = java.net.URLDecoder.decode(
                    path.substring(entriesPrefix.length(), path.length() - "/sources".length()),
                    java.nio.charset.StandardCharsets.UTF_8);
            // 来源追踪同样按 actor 过滤（需求 §8.4）；不可见与不存在同样返回 404
            if (scope.enforced() && !scope.canSee(store.findEntry(id))) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到该记忆条目"), cors);
                return true;
            }
            Map<String, Object> sources = store.entrySources(id);
            if (sources.isEmpty()) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到该记忆条目"), cors);
                return true;
            }
            WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(sources), cors);
            return true;
        }
        // §7.3 [移除] / §7.4 手动恢复：走归档而不是硬删除，用户后悔时能拿回来
        if (path.startsWith(entriesPrefix) && WebUtils.HTTP_METHOD_POST.equals(method)) {
            String rest = path.substring(entriesPrefix.length());
            int slash = rest.lastIndexOf('/');
            String id = java.net.URLDecoder.decode(slash < 0 ? rest : rest.substring(0, slash),
                    java.nio.charset.StandardCharsets.UTF_8);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            if (id.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("条目 id 不能为空"), cors);
                return true;
            }
            // 移除/恢复/撤销都是写操作：不可见条目与不存在同样返回 404，不暴露存在性
            if (scope.enforced() && !scope.canSee(store.findEntry(id))) {
                WebUtils.sendJson(exchange, 404, notFound("记忆条目"), cors);
                return true;
            }
            if ("remove".equals(action)) {
                boolean removed = store.archiveEntryById(id);
                ObjectNode result = removed
                        ? WebUtils.successJson("已移出长期记忆（可在已归档中恢复）")
                        : WebUtils.errorJson("未找到该记忆条目");
                result.put("status", removed ? "ARCHIVED" : "NOT_FOUND");
                WebUtils.sendJson(exchange, removed ? 200 : 404, result, cors);
                return true;
            }
            if ("restore".equals(action)) {
                boolean restored = store.restoreArchivedEntry(id);
                ObjectNode result = restored
                        ? WebUtils.successJson("已恢复到记忆库")
                        : WebUtils.errorJson("未找到该归档条目");
                result.put("status", restored ? "RESTORED" : "NOT_FOUND");
                WebUtils.sendJson(exchange, restored ? 200 : 404, result, cors);
                return true;
            }
            // §5.7 撤销自动/手动晋升：退回短期观察区，只影响目标条目
            if ("unpromote".equals(action)) {
                if (runtime == null) {
                    WebUtils.sendJson(exchange, 503, WebUtils.errorJson("memory service unavailable"), cors);
                    return true;
                }
                try {
                    var outcome = runtime.unpromoteMemoryEntries(List.of(id));
                    ObjectNode result = WebUtils.MAPPER.createObjectNode();
                    result.put("status", outcome.status().name());
                    result.put("count", outcome.candidates().size());
                    if (outcome.status() == MemoryEvolver.PromotionStatus.APPLIED) {
                        result.put("message", "已改回短期观察，条目回到短期观察区");
                        WebUtils.sendJson(exchange, 200, result, cors);
                    } else if (outcome.status() == MemoryEvolver.PromotionStatus.SKIPPED_BUSY) {
                        // 协调器被占用：零写入，如实告知可重试，不伪装成功
                        result.put("message", "梦境整理正在进行，请稍后重试");
                        WebUtils.sendJson(exchange, 409, result, cors);
                    } else {
                        result.put("message", "该条目当前不在长期记忆中");
                        WebUtils.sendJson(exchange, 404, result, cors);
                    }
                } catch (RuntimeException e) {
                    ObjectNode failure = WebUtils.MAPPER.createObjectNode();
                    failure.put("error", e.getMessage() == null ? "撤销失败" : e.getMessage());
                    failure.put("status", "FAILED");
                    WebUtils.sendJson(exchange, 500, failure, cors);
                }
                return true;
            }
            WebUtils.sendNotFound(exchange, cors);
            return true;
        }
        return false;
    }

    /**
     * 记忆自动化 API（需求 §5.3 / §5.6 / §11）。
     *
     * <p>三个入口：只读状态、有界的按需影子评估、档位切换。<b>刻意不提供</b>接受
     * {@code promoted}、阈值或写入模式的接口——自动晋升写入按 §11 尚未开放，
     * 阈值也一律由服务端按档位推导（§5.3「界面只允许预设档位或安全范围」）。</p>
     */
    private boolean handleAutomation(HttpExchange exchange, String path, MemoryStore store,
                                     MemoryActorScope scope, String cors)
            throws IOException {
        String base = WebUtils.API_MEMORY + "/automation";
        if (!path.equals(base) && !path.startsWith(base + "/")) return false;

        var automation = currentAutomation();
        String method = exchange.getRequestMethod();

        if (path.equals(base) && WebUtils.HTTP_METHOD_GET.equals(method)) {
            WebUtils.sendJson(exchange, 200, automationPayload(store, automation, scope), cors);
            return true;
        }
        // 按需影子评估：请求体为空，不接受任何阈值；只读记忆 + 追加审计
        if (path.equals(base + "/shadow/evaluate") && WebUtils.HTTP_METHOD_POST.equals(method)) {
            // 影子评估扫描整个共享记忆库并把结果追加进全局审计：全局操作
            if (!scope.canModifyShared()) {
                WebUtils.sendJson(exchange, 403,
                        WebUtils.errorJson("影子评估扫描共享记忆库，当前身份无权执行"), cors);
                return true;
            }
            if (!automation.shadowEnabled()) {
                WebUtils.sendJson(exchange, 409,
                        WebUtils.errorJson("影子评估未启用（dreaming.automation.mode=off）"), cors);
                return true;
            }
            var evaluator = new com.zl.ai.gladosclaw.memory.ShadowEvaluator(store, automation,
                    new com.zl.ai.gladosclaw.memory.ShadowAuditStore(store.getWorkspace()));
            Map<String, Object> summary = evaluator.evaluateAndRecord();
            ObjectNode result = WebUtils.MAPPER.valueToTree(automationPayload(store, automation, scope));
            result.set("summary", WebUtils.MAPPER.valueToTree(summary));
            WebUtils.sendJson(exchange, 200, result, cors);
            return true;
        }
        if (path.equals(base + "/tier") && WebUtils.HTTP_METHOD_POST.equals(method)) {
            // 档位是全局配置：隔离角色不得替所有人调整自动化档位
            if (!scope.canModifyShared()) {
                WebUtils.sendJson(exchange, 403,
                        WebUtils.errorJson("自动化档位是全局设置，当前身份无权修改"), cors);
                return true;
            }
            JsonNode body = readOptionalJson(exchange);
            if (body == null) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体不能为空"), cors);
                return true;
            }
            // 只接受 tier 一个字段：阈值与模式都不允许由客户端设置
            var fields = body.fieldNames();
            while (fields.hasNext()) {
                String field = fields.next();
                if (!"tier".equals(field)) {
                    WebUtils.sendJson(exchange, 400,
                            WebUtils.errorJson("只支持修改 tier，不接受字段：" + field), cors);
                    return true;
                }
            }
            String requested = body.path("tier").asText("");
            String normalized = com.zl.ai.gladosclaw.config.DreamingConfig.Automation
                    .normalizeTier(requested);
            if (!normalized.equals(requested.trim().toLowerCase(java.util.Locale.ROOT))) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("不支持的档位：" + requested), cors);
                return true;
            }
            if (config.getDreaming() == null) {
                config.setDreaming(new com.zl.ai.gladosclaw.config.DreamingConfig());
            }
            var dreaming = config.getDreaming();
            String previousTier = dreaming.getAutomation().getTier();
            Map<String, Object> previousThresholds = dreaming.getAutomation().thresholds();
            String previousMode = dreaming.getAutomation().getMode();
            dreaming.getAutomation().applyTier(requested);
            try {
                WebUtils.saveConfigStrict(config, logger);
            } catch (Exception saveFailure) {
                // 保存失败必须回滚服务端状态，不谎报成功（§8.2.8）
                dreaming.getAutomation().setMode(previousMode);
                restoreAutomation(dreaming.getAutomation(), previousTier, previousThresholds);
                logger.warn("记忆自动化档位保存失败，已回滚服务端状态",
                        Map.of("error", String.valueOf(saveFailure.getMessage())));
                WebUtils.sendJson(exchange, 500, WebUtils.errorJson("保存自动化档位失败"), cors);
                return true;
            }
            WebUtils.sendJson(exchange, 200, automationPayload(store, dreaming.getAutomation(), scope), cors);
            return true;
        }
        WebUtils.sendNotFound(exchange, cors);
        return true;
    }

    /** 把阈值回滚到给定快照（保存失败时使用）。 */
    private static void restoreAutomation(com.zl.ai.gladosclaw.config.DreamingConfig.Automation automation,
                                          String tier, Map<String, Object> thresholds) {
        automation.setTier(tier);
        Object minScore = thresholds.get("minScore");
        if (minScore instanceof Number n) automation.setMinScore(n.doubleValue());
        Object minRecall = thresholds.get("minRecallCount");
        if (minRecall instanceof Number n) automation.setMinRecallCount(n.intValue());
        Object minQueries = thresholds.get("minUniqueQueries");
        if (minQueries instanceof Number n) automation.setMinUniqueQueries(n.intValue());
        Object minDays = thresholds.get("minStabilityDays");
        if (minDays instanceof Number n) automation.setMinStabilityDays(n.intValue());
        Object perRun = thresholds.get("maxPromotionsPerRun");
        if (perRun instanceof Number n) automation.setMaxPromotionsPerRun(n.intValue());
        Object perDay = thresholds.get("maxPromotionsPerDay");
        if (perDay instanceof Number n) automation.setMaxPromotionsPerDay(n.intValue());
        Object maxChars = thresholds.get("maxContentChars");
        if (maxChars instanceof Number n) automation.setMaxContentChars(n.intValue());
    }

    /**
     * MX-10：保存整理计划（frequency + timezone），只改计划，不改变 enabled 与自动化档位。
     *
     * <p>frequency 接受「每天 HH:mm」或 5 段 UNIX Cron（自定义计划原样保留，不覆盖）。
     * timezone 接受 IANA 时区或空（跟随系统）。持久化失败回滚内存值并返回可读失败；
     * 保存成功后热刷新调度器（stop/start 去重，不中断正在执行的 sweep）。</p>
     */
    private void handleDreamingSchedule(HttpExchange exchange, String cors) throws IOException {
        JsonNode body = readOptionalJson(exchange);
        if (body == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体不能为空"), cors);
            return;
        }
        if (config.getDreaming() == null) {
            config.setDreaming(new com.zl.ai.gladosclaw.config.DreamingConfig());
        }
        var dreaming = config.getDreaming();

        String frequency = body.path("frequency").asText(null);
        String timezone = body.path("timezone").asText(null);

        String normalizedFrequency = dreaming.getFrequency();
        if (frequency != null && !frequency.isBlank()) {
            normalizedFrequency = normalizeDreamingFrequency(frequency.trim());
            if (normalizedFrequency == null) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("frequency 必须是每天 HH:mm（如 03:00）或 5 段 Cron 表达式"), cors);
                return;
            }
        }

        String normalizedTimezone = dreaming.getTimezone();
        if (timezone != null) {
            String tz = timezone.trim();
            if (tz.isEmpty()) {
                normalizedTimezone = "";
            } else {
                try {
                    java.time.ZoneId.of(tz);
                    normalizedTimezone = tz;
                } catch (Exception e) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("无效的时区：" + tz), cors);
                    return;
                }
            }
        }

        String previousFrequency = dreaming.getFrequency();
        String previousTimezone = dreaming.getTimezone();
        dreaming.setFrequency(normalizedFrequency);
        dreaming.setTimezone(normalizedTimezone);
        try {
            WebUtils.saveConfigStrict(config, logger);
        } catch (Exception saveFailure) {
            dreaming.setFrequency(previousFrequency);
            dreaming.setTimezone(previousTimezone);
            logger.warn("整理计划保存失败，已回滚服务端状态",
                    Map.of("error", String.valueOf(saveFailure.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("保存整理计划失败"), cors);
            return;
        }
        var scheduler = runtime.getDreamingScheduler();
        if (scheduler != null) scheduler.refreshConfig(dreaming);

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("frequency", normalizedFrequency);
        result.put("timezone", normalizedTimezone);
        result.put("enabled", dreaming.isEnabled());
        if (scheduler != null) {
            Object next = scheduler.statusSnapshot().get("nextRunAtMs");
            if (next instanceof Number n) result.put("nextRunAtMs", n.longValue());
        }
        result.put("message", "整理计划已保存");
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    /** MX-10：每天 HH:mm 转成 5 段 cron；非法表达式返回 null。 */
    private String normalizeDreamingFrequency(String input) {
        if (input.matches("^([01]?\\d|2[0-3]):([0-5]\\d)$")) {
            String[] parts = input.split(":");
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);
            return minute + " " + hour + " * * *";
        }
        try {
            com.cronutils.parser.CronParser parser = new com.cronutils.parser.CronParser(
                    com.cronutils.model.definition.CronDefinitionBuilder
                            .instanceDefinitionFor(com.cronutils.model.CronType.UNIX));
            parser.parse(input);
            return input;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private com.zl.ai.gladosclaw.config.DreamingConfig.Automation currentAutomation() {
        if (config.getDreaming() == null) {
            config.setDreaming(new com.zl.ai.gladosclaw.config.DreamingConfig());
        }
        return config.getDreaming().getAutomation();
    }

    /** 自动化状态与最近影子决策（只读，供概览与设置视图展示）。 */
    private ObjectNode automationPayload(MemoryStore store,
                                         com.zl.ai.gladosclaw.config.DreamingConfig.Automation automation,
                                         MemoryActorScope scope) {
        ObjectNode payload = WebUtils.MAPPER.createObjectNode();
        payload.put("mode", automation.getMode());
        payload.put("tier", automation.getTier());
        payload.put("shadowEnabled", automation.shadowEnabled());
        payload.put("writesMemory", false);   // 本阶段结构上不存在写入档位
        payload.put("strategyVersion", automation.fingerprint());
        payload.set("thresholds", WebUtils.MAPPER.valueToTree(automation.thresholds()));
        // 档位可选值：界面只能选预设档位，不能传阈值
        var tiers = payload.putArray("availableTiers");
        tiers.add(com.zl.ai.gladosclaw.config.DreamingConfig.Automation.TIER_CONSERVATIVE);
        tiers.add(com.zl.ai.gladosclaw.config.DreamingConfig.Automation.TIER_BALANCED);
        tiers.add(com.zl.ai.gladosclaw.config.DreamingConfig.Automation.TIER_EAGER);

        var audit = new com.zl.ai.gladosclaw.memory.ShadowAuditStore(store.getWorkspace());
        var recent = audit.recent(50);
        // 审计记录是对整个共享记忆库的评估结果（含脱敏预览），没有逐条归属：
        // 隔离时只对可查看他人会话的角色开放（fail closed），隔离角色看到空审计。
        boolean auditVisible = scope.canSeeShared();
        payload.set("recentDecisions", auditVisible
                ? com.zl.ai.gladosclaw.memory.ShadowAuditStore.toArray(recent)
                : WebUtils.MAPPER.createArrayNode());

        ObjectNode summary = payload.putObject("summary");
        int wouldPromote = 0;
        int keepObserving = 0;
        int needsConfirmation = 0;
        int blocked = 0;
        if (auditVisible) {
            for (ObjectNode record : recent) {
                switch (record.path("decision").asText("")) {
                    case "WOULD_PROMOTE" -> wouldPromote++;
                    case "KEEP_OBSERVING" -> keepObserving++;
                    case "NEEDS_CONFIRMATION" -> needsConfirmation++;
                    case "BLOCKED" -> blocked++;
                    default -> { }
                }
            }
        }
        summary.put("total", auditVisible ? recent.size() : 0);
        summary.put("wouldPromote", wouldPromote);
        summary.put("keepObserving", keepObserving);
        summary.put("needsConfirmation", needsConfirmation);
        summary.put("blocked", blocked);
        return payload;
    }

    /** 记忆库列表查询：type + 可选 q/sort/page/pageSize（需求 §7.1 / §12.2 / MX-09）。 */
    private void handleLibraryQuery(HttpExchange exchange, MemoryStore store,
                                    MemoryActorScope scope, String cors) throws IOException {
        String type = WebUtils.queryParam(exchange, "type");
        String normalized = (type == null || type.isBlank()) ? "short_term"
                : type.trim().toLowerCase(java.util.Locale.ROOT);
        if (!LIBRARY_TYPES.contains(normalized)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("不支持的 type：" + type), cors);
            return;
        }
        String q = WebUtils.queryParam(exchange, "q");
        if (q != null) {
            q = q.trim();
            if (q.length() > 200) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("搜索词过长（最多 200 字符）"), cors);
                return;
            }
        }
        String sort = WebUtils.queryParam(exchange, "sort");
        if (sort != null && !sort.isBlank()
                && !"created_desc".equals(sort.trim()) && !"recall_desc".equals(sort.trim())) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("不支持的 sort：" + sort), cors);
            return;
        }
        Integer page = null;
        Integer pageSize = null;
        String pageRaw = WebUtils.queryParam(exchange, "page");
        String pageSizeRaw = WebUtils.queryParam(exchange, "pageSize");
        if (pageRaw != null || pageSizeRaw != null) {
            try {
                if (pageRaw != null && !pageRaw.isBlank()) page = Integer.parseInt(pageRaw.trim());
                if (pageSizeRaw != null && !pageSizeRaw.isBlank()) pageSize = Integer.parseInt(pageSizeRaw.trim());
            } catch (NumberFormatException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("page/pageSize 必须为整数"), cors);
                return;
            }
            if (page != null && page < 1) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("page 必须从 1 开始"), cors);
                return;
            }
            if (pageSize != null && (pageSize < 1 || pageSize > 100)) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("pageSize 须在 1 到 100 之间"), cors);
                return;
            }
        }
        String countsOnlyRaw = WebUtils.queryParam(exchange, "countsOnly");
        boolean countsOnly = "true".equalsIgnoreCase(countsOnlyRaw) || "1".equals(countsOnlyRaw);
        WebUtils.sendJson(exchange, 200,
                libraryPayload(store, scope, normalized, q, sort, page, pageSize, countsOnly), cors);
    }

    /** 记忆库列表（需求 §7.1 / §12.2 / MX-09）。 */
    private ObjectNode libraryPayload(MemoryStore store, MemoryActorScope scope, String type,
                                      String q, String sort, Integer page, Integer pageSize,
                                      boolean countsOnly) {
        String normalized = type == null || type.isBlank() ? "short_term"
                : type.trim().toLowerCase(java.util.Locale.ROOT);
        List<MemoryEntry> items = switch (normalized) {
            case "long_term" -> scopedEntries(scope, store.getLongTermEntries());
            case "archived" -> scopedEntries(scope, store.getArchivedEntries());
            case "short_term" -> scopedEntries(scope, store.getShortTermEntries());
            default -> List.of();
        };
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("type", normalized);
        ObjectNode counts = result.putObject("counts");
        // 需求 §8.4：计数与列表使用同一套可见性，不得通过 counts 泄露他人条目数；
        // counts 恒为可见分类总量，不随搜索词/分页改变（MX-09）。
        counts.put("short_term", scopedEntries(scope, store.getShortTermEntries()).size());
        counts.put("long_term", scopedEntries(scope, store.getLongTermEntries()).size());
        counts.put("archived", scopedEntries(scope, store.getArchivedEntries()).size());

        // MX-09：仅取计数（顶部概览/二级 tab）时不拉取条目正文，避免全量短期记忆内容。
        if (countsOnly) {
            return result;
        }

        boolean hasAnyParam = q != null || sort != null || page != null || pageSize != null;
        if (!hasAnyParam) {
            result.set("items", entriesArray(items));
            return result;
        }

        // 先按 actor 可见性过滤（items 已做），再搜索、计数、排序、分页（MX-09）
        String query = q == null ? "" : q.trim();
        List<MemoryEntry> filtered = items;
        if (!query.isEmpty()) {
            String needle = query.toLowerCase(java.util.Locale.ROOT);
            filtered = items.stream()
                    .filter(e -> e.getContent() != null
                            && e.getContent().toLowerCase(java.util.Locale.ROOT).contains(needle))
                    .toList();
        }
        String sortKey = (sort == null || sort.isBlank()) ? "created_desc" : sort.trim();
        List<MemoryEntry> sorted = new ArrayList<>(filtered);
        sorted.sort(libraryComparator(sortKey));

        if (page == null && pageSize == null) {
            result.set("items", entriesArray(sorted));
            return result;
        }

        int effectivePage = page == null ? 1 : page;
        int effectivePageSize = pageSize == null ? 20 : pageSize;
        int totalMatched = sorted.size();
        int totalPages = totalMatched == 0 ? 0
                : (int) Math.ceil((double) totalMatched / effectivePageSize);
        List<MemoryEntry> pageItems = List.of();
        if (totalMatched > 0 && effectivePage <= totalPages) {
            int from = (effectivePage - 1) * effectivePageSize;
            int to = Math.min(totalMatched, from + effectivePageSize);
            pageItems = new ArrayList<>(sorted.subList(from, to));
        }
        result.put("page", effectivePage);
        result.put("pageSize", effectivePageSize);
        result.put("totalMatched", totalMatched);
        result.put("totalPages", totalPages);
        result.set("items", entriesArray(pageItems));
        return result;
    }

    /** MX-09 稳定排序：时间缺失排后面，同值用 id 次排序；recallCount 缺失按默认 0。 */
    private java.util.Comparator<MemoryEntry> libraryComparator(String sort) {
        java.util.Comparator<MemoryEntry> byId = java.util.Comparator.comparing(
                e -> e.getId() == null ? "" : e.getId());
        if ("recall_desc".equals(sort)) {
            return java.util.Comparator.comparingInt((MemoryEntry e) -> e.getRecallCount())
                    .reversed().thenComparing(byId);
        }
        return java.util.Comparator.comparing(
                        (MemoryEntry e) -> e.getCreatedAt() == null
                                ? java.time.Instant.MIN : e.getCreatedAt())
                .reversed().thenComparing(byId);
    }

    /** 按当前 actor 过滤条目列表；未启用隔离时原样返回。 */
    private List<MemoryEntry> scopedEntries(MemoryActorScope scope, List<MemoryEntry> entries) {
        return scope.enforced() ? entries.stream().filter(scope::canSee).toList() : entries;
    }

    /** 当前 actor 可见的全量条目（供统计口径使用）。 */
    private List<MemoryEntry> visibleEntries(MemoryStore store, MemoryActorScope scope) {
        return scopedEntries(scope, store.getEntries());
    }

    /** 统一的任务不存在响应（隔离时也用它掩盖"存在但不可见"）。 */
    private ObjectNode notFound(String what) {
        ObjectNode missing = WebUtils.errorJson("未找到该" + what);
        missing.put("status", "NOT_FOUND");
        return missing;
    }

    /** 编辑后保留：写入用户编辑的内容并标记为用户确认，随后进入晋升流程。 */
    private void handleCandidateEdit(HttpExchange exchange, MemoryStore store, String id, String cors)
            throws IOException {
        JsonNode body = readOptionalJson(exchange);
        if (body == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体不能为空"), cors);
            return;
        }
        String content = body.path("content").asText(null);
        Double importance = body.has("importance") ? body.path("importance").asDouble() : null;
        List<String> tags = null;
        if (body.has("tags") && body.path("tags").isArray()) {
            tags = new ArrayList<>();
            for (JsonNode tag : body.path("tags")) {
                if (tag.isTextual() && !tag.asText().isBlank()) tags.add(tag.asText().trim());
            }
        }
        boolean updated = store.editEntry(id, content, importance, tags);
        ObjectNode result = updated
                ? WebUtils.successJson("已保存你的修改")
                : WebUtils.errorJson("未找到该候选");
        result.put("status", updated ? "EDITED" : "NOT_FOUND");
        if (updated) {
            result.set("item", entryToJson(store.findEntry(id)));
        }
        WebUtils.sendJson(exchange, updated ? 200 : 404, result, cors);
    }

    /** 确认保留：标记用户确认后走既有晋升流程，绝不绕过晋升门槛的结构检查。 */
    private void handleCandidateConfirm(HttpExchange exchange, MemoryStore store,
                                        AgentRuntime runtime, String id, String cors)
            throws IOException {
        if (runtime == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("memory service unavailable"), cors);
            return;
        }
        JsonNode body = readOptionalJson(exchange);
        String expectedFingerprint = body == null ? "" : body.path("expectedFingerprint").asText("");
        if (!store.confirmEntry(id)) {
            ObjectNode missing = WebUtils.errorJson("未找到该候选");
            missing.put("status", "NOT_FOUND");
            WebUtils.sendJson(exchange, 404, missing, cors);
            return;
        }
        try {
            MemoryEvolver.PromotionResult outcome = runtime
                    .promoteMemoryCandidatesByIds(List.of(id), true, expectedFingerprint);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("status", outcome.status().name());
            result.put("applied", outcome.status() == MemoryEvolver.PromotionStatus.APPLIED);
            result.put("count", outcome.candidates().size());
            result.set("items", candidatesArray(outcome.candidates()));
            WebUtils.sendJson(exchange, 200, result, cors);
        } catch (RuntimeException e) {
            ObjectNode failure = WebUtils.MAPPER.createObjectNode();
            failure.put("error", e.getMessage() == null ? "确认失败" : e.getMessage());
            failure.put("status", "FAILED");
            WebUtils.sendJson(exchange, 500, failure, cors);
        }
    }

    /**
     * 复盘与改进聚合（需求 §12.3）。
     *
     * <p>只读：汇总数量与项目列表，不提供任何跨类型审批入口。审批必须调用各类型
     * 自己的 API（记忆确认、{@code /api/reflection/proposals/{id}/approve}、
     * {@code /api/reflection/prompt-variants/{id}/apply}）。</p>
     */
    private boolean handleReview(HttpExchange exchange, String path, MemoryStore store,
                                 AgentRuntime runtime, MemoryActorScope scope, String cors) throws IOException {
        if (!WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) return false;
        boolean summaryPath = (WebUtils.API_MEMORY + "/review-summary").equals(path);
        boolean itemsPath = (WebUtils.API_MEMORY + "/review-items").equals(path);
        if (!summaryPath && !itemsPath) return false;
        // 需求 §8.4：记忆类聚合按 actor 过滤；Prompt/工具提案是全局共享内容，
        // 对隔离角色整体隐藏（fail closed），与共享条目同一套角色判定。
        var aggregator = scope.enforced()
                ? new com.zl.ai.gladosclaw.memory.ReviewAggregator(store, scope.visibility(),
                        scope.canSeeShared())
                : new com.zl.ai.gladosclaw.memory.ReviewAggregator(store);
        var optimizer = runtime == null ? null : runtime.getPromptOptimizer();
        var engine = runtime == null ? null : runtime.getReflectionEngine();
        Object payload = summaryPath
                ? aggregator.summary(optimizer, engine)
                : aggregator.items(WebUtils.queryParam(exchange, "type"), optimizer, engine);
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(payload), cors);
        return true;
    }

    /** 记忆库条目序列化：带上用户动作状态与来源徽标所需字段。 */
    private ArrayNode entriesArray(List<MemoryEntry> entries) {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (MemoryEntry entry : entries) {
            result.add(entryToJson(entry));
        }
        return result;
    }

    private ObjectNode entryToJson(MemoryEntry entry) {
        ObjectNode item = WebUtils.MAPPER.createObjectNode();
        if (entry == null) return item;
        item.put("id", entry.getId());
        item.put("content", entry.getContent());
        item.put("importance", entry.getImportance());
        item.put("score", entry.computeScore());
        item.put("source", entry.getSource());
        item.put("origin", entry.getOrigin() == null ? "UNKNOWN" : entry.getOrigin().name());
        item.put("sessionKind", entry.getSessionKind() == null ? "UNKNOWN" : entry.getSessionKind().name());
        item.put("promoted", entry.isPromoted());
        item.put("userConfirmed", entry.isUserConfirmed());
        item.put("rejected", entry.isRejected());
        item.put("recallCount", entry.getRecallCount());
        item.put("uniqueQueries", entry.getUniqueQueryCount());
        item.put("consolidationCount", entry.getConsolidationCount());
        item.put("createdAt", entry.getCreatedAt() == null ? null : entry.getCreatedAt().toString());
        item.put("lastRecalledAt", entry.getLastRecalledAt() == null
                ? null : entry.getLastRecalledAt().toString());
        item.set("tags", WebUtils.MAPPER.valueToTree(entry.getTags() == null ? List.of() : entry.getTags()));
        return item;
    }

    // ==================== 反思候选（需求 §6.3 / §11.3） ====================

    /**
     * 反思候选端点族。
     *
     * <ul>
     *   <li>{@code GET  /api/memory/reflections?status=pending} — 反思队列</li>
     *   <li>{@code POST /api/memory/reflections/{id}/confirm} — 保留为长期记忆</li>
     *   <li>{@code POST /api/memory/reflections/{id}/ignore} — 忽略</li>
     * </ul>
     *
     * <p>确认是用户显式动作，因此直接写入一条"用户确认"的记忆并完成晋升；未确认的
     * 反思永远停留在队列里，不会因为存在而被注入上下文或参与晋升评估（§16 阶段四）。</p>
     *
     * @return true 表示路径已被本方法处理
     */
    private boolean handleReflections(HttpExchange exchange, String path, MemoryStore store,
                                      AgentRuntime runtime, MemoryActorScope scope, String cors) throws IOException {
        String base = WebUtils.API_MEMORY + "/reflections";
        if (!path.startsWith(base)) return false;
        var reflections = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore(
                config.getWorkspacePath());
        String method = exchange.getRequestMethod();

        if (base.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
            String status = WebUtils.queryParam(exchange, "status");
            // 需求 §8.4：反思候选按来源会话归属过滤，counts 用同一套可见性重算
            List<com.zl.ai.gladosclaw.memory.reflection.ReflectionItem> visible =
                    reflections.byStatus(status).stream()
                            .filter(item -> canSeeReflection(scope, item))
                            .toList();
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.set("items", WebUtils.MAPPER.valueToTree(reflectionItemsToJson(visible, runtime)));
            result.set("counts", WebUtils.MAPPER.valueToTree(
                    visibleReflectionCounts(reflections, scope)));
            WebUtils.sendJson(exchange, 200, result, cors);
            return true;
        }
        if (path.startsWith(base + "/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
            String rest = path.substring(base.length() + 1);
            int slash = rest.lastIndexOf('/');
            String id = java.net.URLDecoder.decode(slash < 0 ? rest : rest.substring(0, slash),
                    java.nio.charset.StandardCharsets.UTF_8);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            var item = reflections.find(id);
            if (item == null || !canSeeReflection(scope, item)) {
                ObjectNode missing = WebUtils.errorJson("未找到该反思候选");
                missing.put("status", "NOT_FOUND");
                WebUtils.sendJson(exchange, 404, missing, cors);
                return true;
            }
            if ("ignore".equals(action)) {
                reflections.setStatus(id, com.zl.ai.gladosclaw.memory.reflection.ReflectionItem.STATUS_IGNORED, null);
                ObjectNode result = WebUtils.successJson("已忽略该反思");
                result.put("status", "IGNORED");
                WebUtils.sendJson(exchange, 200, result, cors);
                return true;
            }
            if ("confirm".equals(action)) {
                handleReflectionConfirm(exchange, store, runtime, reflections, item, scope, cors);
                return true;
            }
            WebUtils.sendNotFound(exchange, cors);
            return true;
        }
        return false;
    }

    /** 反思候选可见性：有来源会话按归属判定；无来源的按共享条目判定（fail closed）。 */
    private boolean canSeeReflection(MemoryActorScope scope,
                                     com.zl.ai.gladosclaw.memory.reflection.ReflectionItem item) {
        if (!scope.enforced()) return true;
        String key = item.getSourceSessionKey();
        return key == null || key.isBlank() ? scope.canSeeShared() : scope.canSeeSession(key);
    }

    /** 与列表同一套可见性的状态计数（不得通过 counts 泄露他人候选数）。 */
    private Map<String, Integer> visibleReflectionCounts(
            com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore reflections,
            MemoryActorScope scope) {
        Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (var item : reflections.all()) {
            if (!canSeeReflection(scope, item)) continue;
            counts.merge(item.getStatus(), 1, Integer::sum);
        }
        return counts;
    }

    /**
     * 保留反思为长期记忆。
     *
     * <p>用户确认是可信来源（需求 §13.3），因此写入的记忆带 {@code OWNER} 来源与
     * 用户确认标记；随后走与其它确认完全相同的晋升流程（同一门槛、同一版本锁）。</p>
     *
     * <p>幂等（需求 §13.5 / §15.1）：先用 {@code claimForConfirm} 原子认领，只有认领
     * 成功才写入记忆条目。重复点击或并发请求拿到的是"已处理"，而不是第二条记忆。</p>
     */
    private void handleReflectionConfirm(HttpExchange exchange, MemoryStore store, AgentRuntime runtime,
                                         com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore reflections,
                                         com.zl.ai.gladosclaw.memory.reflection.ReflectionItem item,
                                         MemoryActorScope scope, String cors) throws IOException {
        if (runtime == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("memory service unavailable"), cors);
            return;
        }
        var claimed = reflections.claimForConfirm(item.getId());
        if (claimed == null) {
            var current = reflections.find(item.getId());
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            if (current != null
                    && com.zl.ai.gladosclaw.memory.reflection.ReflectionItem.STATUS_CONFIRMED
                        .equals(current.getStatus())) {
                // 已经确认过：返回同一条记忆，不再写入第二条
                result.put("status", "ALREADY_CONFIRMED");
                result.put("applied", true);
                result.put("entryId", current.getPromotedEntryId());
                result.put("message", "该反思已经保留为长期记忆");
                WebUtils.sendJson(exchange, 200, result, cors);
            } else {
                result.put("status", "CONFLICT");
                result.put("applied", false);
                result.put("error", "该反思已被忽略或正在处理中");
                WebUtils.sendJson(exchange, 409, result, cors);
            }
            return;
        }

        List<String> tags = new ArrayList<>();
        tags.add("reflection");
        tags.add(String.valueOf(claimed.getType()));
        if (claimed.getSourceSessionKey() != null && !claimed.getSourceSessionKey().isBlank()) {
            tags.add("session_key:" + claimed.getSourceSessionKey());
        }
        MemoryEntry entry = new MemoryEntry(claimed.getContent(), 0.75, tags,
                "reflection_confirm", com.zl.ai.gladosclaw.memory.MemoryOrigin.OWNER,
                com.zl.ai.gladosclaw.memory.MemorySessionKind.INTERACTIVE);
        entry.setUserConfirmed(true);
        entry.setConfirmedAt(java.time.Instant.now());
        // 隔离时显式标记归属用户：即使来源会话日后被删除，条目仍然只对本人可见
        if (scope.enforced() && scope.actor() != null) {
            entry.setActor(scope.actor());
        }
        store.appendEntries(List.of(entry));

        try {
            MemoryEvolver.PromotionResult outcome = runtime
                    .promoteMemoryCandidatesByIds(List.of(entry.getId()), true, "");
            reflections.setStatus(claimed.getId(),
                    com.zl.ai.gladosclaw.memory.reflection.ReflectionItem.STATUS_CONFIRMED,
                    entry.getId());
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("status", outcome.status().name());
            result.put("applied", outcome.status() == MemoryEvolver.PromotionStatus.APPLIED);
            result.put("entryId", entry.getId());
            WebUtils.sendJson(exchange, 200, result, cors);
        } catch (RuntimeException e) {
            // 晋升失败：把认领退回待复核，避免条目卡在"已确认但没有记忆"的半状态
            reflections.setStatus(claimed.getId(),
                    com.zl.ai.gladosclaw.memory.reflection.ReflectionItem.STATUS_PENDING, null);
            ObjectNode failure = WebUtils.MAPPER.createObjectNode();
            failure.put("error", e.getMessage() == null ? "保留失败" : e.getMessage());
            failure.put("status", "FAILED");
            WebUtils.sendJson(exchange, 500, failure, cors);
        }
    }

    /**
     * 反思候选项序列化（不含内部存储细节）。
     *
     * <p>附带 {@code sourceAvailable}：来源会话已被删除时页面必须显示"来源不可用"，
     * 而不是渲染一个必然打不开的链接（需求 §5.5）。</p>
     */
    private ArrayNode reflectionItemsToJson(
            List<com.zl.ai.gladosclaw.memory.reflection.ReflectionItem> items,
            AgentRuntime runtime) {
        var known = runtime == null || runtime.getSessionManager() == null
                ? java.util.Set.<String>of() : runtime.getSessionManager().getSessionKeys();
        ArrayNode array = WebUtils.MAPPER.createArrayNode();
        for (var item : items) {
            ObjectNode node = array.addObject();
            node.put("id", item.getId());
            node.put("type", item.getType());
            node.put("content", item.getContent());
            node.put("status", item.getStatus());
            node.put("sourceSessionKey", item.getSourceSessionKey());
            node.put("sourceTitle", item.getSourceTitle());
            node.put("sourceTurn", item.getSourceTurn());
            node.put("evidenceLevel", item.getEvidenceLevel());
            node.put("createdAt", item.getCreatedAt() == null ? null : item.getCreatedAt().toString());
            node.put("promotedEntryId", item.getPromotedEntryId());
            node.put("configVersion", item.getConfigVersion());
            String sourceKey = item.getSourceSessionKey();
            node.put("sourceAvailable", sourceKey != null && !sourceKey.isBlank()
                    && known.contains(sourceKey));
        }
        return array;
    }

    // ==================== 对话日记（需求 §12.1） ====================

    /**
     * 对话日记端点族。
     *
     * <ul>
     *   <li>{@code GET  /api/memory/diary/today} — 今天的结构化日记</li>
     *   <li>{@code GET  /api/memory/diary/{date}/sources} — 某天的来源会话明细</li>
     *   <li>{@code POST /api/memory/diary/generate} — 生成/更新某天日记（幂等）</li>
     *   <li>{@code POST /api/memory/diary/dreams-section/retry} — 重试同步 DREAMS.md 分区</li>
     *   <li>{@code PUT  /api/memory/diary/exclusions/{sessionKey}} — 不纳入今日日记</li>
     *   <li>{@code DELETE /api/memory/diary/exclusions/{sessionKey}} — 恢复纳入日记</li>
     * </ul>
     *
     * <p>来源范围由服务端固定为 Web 主对话：请求体里的 {@code scope} 一律不参与
     * 范围决策（需求 §13.1），只写入审计日志便于排查误用。</p>
     *
     * <p>用户隔离（需求 §13.6）：来源收集、来源可用性、排除/恢复全部使用当前请求
     * actor 的策略与存储；身份不可用且需要隔离时直接 403，不做任何"降级到全部可见"
     * 的兜底。</p>
     *
     * @return true 表示路径已被本方法处理
     */
    private boolean handleDiary(HttpExchange exchange, String path, AgentRuntime runtime, String cors)
            throws IOException {
        if (runtime == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("memory service unavailable"), cors);
            return true;
        }
        String method = exchange.getRequestMethod();
        String base = WebUtils.API_MEMORY + "/diary";
        DiaryContext context = diaryContext(exchange);
        if (context == null) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), cors);
            return true;
        }
        var service = context.service();
        String actor = context.actor();

        if ((base + "/today").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("date", service.today());
            var todayDiary = service.diary(service.today());
            result.set("diary", diaryToJson(todayDiary, service.exclusions(),
                    service.sourceAvailability(todayDiary, actor)));
            WebUtils.sendJson(exchange, 200, result, cors);
            return true;
        }
        if (path.startsWith(base + "/exclusions/")
                && (WebUtils.HTTP_METHOD_PUT.equals(method)
                    || WebUtils.HTTP_METHOD_DELETE.equals(method))) {
            String sessionKey = java.net.URLDecoder.decode(
                    path.substring((base + "/exclusions/").length()),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (sessionKey.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("sessionKey 不能为空"), cors);
                return true;
            }
            // 伪造 sessionKey 既不能操作他人数据，也不能把任意字符串写进排除列表
            if (!isExistingSession(sessionKey)) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("会话不存在"), cors);
                return true;
            }
            if (!service.canWrite(sessionKey)) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权修改该会话的日记排除状态"), cors);
                return true;
            }
            if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                JsonNode body = readOptionalJson(exchange);
                String reason = body == null ? "user_excluded"
                        : body.path("reason").asText("user_excluded");
                service.exclude(sessionKey, reason, actor);
                ObjectNode result = WebUtils.successJson("该会话不再纳入今日日记");
                result.put("sessionKey", sessionKey);
                result.put("excluded", true);
                WebUtils.sendJson(exchange, 200, result, cors);
            } else {
                boolean restored = service.restore(sessionKey, actor);
                ObjectNode result = WebUtils.successJson(restored ? "该会话已恢复纳入日记" : "该会话原本未排除");
                result.put("sessionKey", sessionKey);
                result.put("excluded", false);
                WebUtils.sendJson(exchange, 200, result, cors);
            }
            return true;
        }
        if (path.startsWith(base + "/") && path.endsWith("/sources")
                && WebUtils.HTTP_METHOD_GET.equals(method)) {
            String date = path.substring(base.length() + 1, path.length() - "/sources".length());
            WebUtils.sendJson(exchange, 200,
                    WebUtils.MAPPER.valueToTree(service.sources(date, actor)), cors);
            return true;
        }
        if ((base + "/dreams-section/retry").equals(path)
                && WebUtils.HTTP_METHOD_POST.equals(method)) {
            JsonNode body = readOptionalJson(exchange);
            String date = body == null ? "" : body.path("date").asText("");
            var synced = service.resyncDreamSection(date);
            if (synced == null) {
                ObjectNode missing = WebUtils.errorJson("当天还没有结构化日记，请先整理");
                missing.put("status", "NOT_FOUND");
                WebUtils.sendJson(exchange, 404, missing, cors);
                return true;
            }
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("status", "SYNCED");
            result.put("dreamSectionWritten", com.zl.ai.gladosclaw.memory.diary.DailyDiaryService
                    .DreamSectionStatus.WRITTEN.name().equals(synced.getDreamSectionStatus()));
            result.put("message", synced.getDreamSectionError() == null
                    || synced.getDreamSectionError().isBlank()
                    ? "DREAMS.md 日记分区已同步" : synced.getDreamSectionError());
            result.set("diary", diaryToJson(synced, service.exclusions(),
                    service.sourceAvailability(synced, actor)));
            WebUtils.sendJson(exchange, 200, result, cors);
            return true;
        }
        // 验收 §1 P1：旧式共享日记的处置。默认列出待认领的日期（不猜归属），
        // 由用户显式按日期认领；isolated=false 的历史分区不会被自动分配给任何人。
        if ((base + "/legacy-sections").equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
            var legacy = evolverDiary().legacyDiarySections();
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("count", legacy.size());
            // 决策（2026-10-11）：仅管理员可认领 + 管理员预分配；前端据此隐藏非管理员的认领入口。
            result.put("canClaim", OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN));
            result.put("note", "这些是启用用户隔离前生成的共享日记，尚未归属任何用户。"
                    + "只有管理员可以认领或预分配归属；系统不会根据会话或文件名猜测所有者。");
            ArrayNode dates = result.putArray("dates");
            legacy.keySet().forEach(dates::add);
            WebUtils.sendJson(exchange, 200, result, cors);
            return true;
        }
        if ((base + "/legacy-sections/claim").equals(path)
                && WebUtils.HTTP_METHOD_POST.equals(method)) {
            JsonNode body = readOptionalJson(exchange);
            String date = body == null ? "" : body.path("date").asText("");
            if (!com.zl.ai.gladosclaw.memory.DreamDiaryStore.isValidDate(date)) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("date 必须是 ISO 自然日"), cors);
                return true;
            }
            // 决策（2026-10-11）：仅管理员可认领 + 管理员预分配（target 可归属指定用户）。
            if (!OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN)) {
                AuditLog.denied("memory.diary.legacy.claim", actor,
                        exchange.getRequestURI().getPath(), "missing operator.admin");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("只有管理员可以认领历史日记"), cors);
                return true;
            }
            String target = body == null ? "" : body.path("target").asText("").trim();
            String assignee = target.isBlank() ? actor : target;
            try {
                boolean claimed = evolverDiary().claimLegacySection(assignee, date);
                ObjectNode result = WebUtils.MAPPER.createObjectNode();
                result.put("status", claimed ? "CLAIMED" : "NOT_FOUND");
                result.put("date", date);
                result.put("assignedTo", assignee);
                result.put("message", claimed
                        ? "历史日记已归属到 " + assignee : "没有该日期的历史共享日记");
                WebUtils.sendJson(exchange, claimed ? 200 : 404, result, cors);
            } catch (RuntimeException e) {
                ObjectNode failure = WebUtils.errorJson(
                        e.getMessage() == null ? "认领失败" : e.getMessage());
                failure.put("status", "FAILED");
                WebUtils.sendJson(exchange, 409, failure, cors);
            }
            return true;
        }
        if ((base + "/generate").equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
            JsonNode body = readOptionalJson(exchange);
            String date = body == null ? "" : body.path("date").asText("");
            String mode = body == null ? "update" : body.path("mode").asText("update");
            String requestedScope = body == null ? "" : body.path("scope").asText("");
            if (!requestedScope.isBlank()
                    && !com.zl.ai.gladosclaw.memory.diary.WebMainChatScope
                            .SCOPE_WEB_MAIN_CHAT_ONLY.equalsIgnoreCase(requestedScope)) {
                // §13.1：服务端固定策略，忽略并留痕，不报错也不扩大范围
                logger.warn("Diary generate requested a non-web scope; ignoring per server policy",
                        Map.of("requested_scope", requestedScope));
            }
            var outcome = service.generate(date, "update".equalsIgnoreCase(mode) || mode.isBlank(), actor);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("status", outcome.status().name());
            result.put("applied", outcome.applied());
            result.put("message", outcome.message() == null ? "" : outcome.message());
            result.put("scope", com.zl.ai.gladosclaw.memory.diary.WebMainChatScope
                    .SCOPE_WEB_MAIN_CHAT_ONLY);
            // 验收 §3 P1：结构化日记与 DREAMS.md 分区分别反馈，写入失败不能显示成完全成功
            result.put("dreamSectionWritten", outcome.dreamSectionWritten());
            result.put("warning", outcome.warning());
            result.set("diary", diaryToJson(outcome.diary(), service.exclusions(),
                    service.sourceAvailability(outcome.diary(), actor)));
            int status = outcome.status() == com.zl.ai.gladosclaw.memory.diary.DailyDiaryService
                    .GenerateStatus.SKIPPED_BUSY ? 409 : 200;
            WebUtils.sendJson(exchange, status, result, cors);
            return true;
        }
        WebUtils.sendNotFound(exchange, cors);
        return true;
    }

    /** 会话是否真实存在（用于拒绝伪造 sessionKey 的排除/恢复请求）。 */
    private boolean isExistingSession(String sessionKey) {
        var sessions = runtime == null ? null : runtime.getSessionManager();
        return sessions != null && sessions.getSessionKeys().contains(sessionKey);
    }

    /**
     * DREAMS.md 存储（旧式共享分区的列表与认领）。
     *
     * <p>用工作空间根构造，与 {@code DreamDiaryStore} 的默认解析一致；当前没有 evolver
     * 时也返回可用实例，保证"历史分区可见性"不依赖梦境是否启用。</p>
     */
    private com.zl.ai.gladosclaw.memory.DreamDiaryStore evolverDiary() {
        var evolver = runtime == null ? null : runtime.getMemoryEvolver();
        if (evolver != null && evolver.getDreamDiary() != null) return evolver.getDreamDiary();
        return new com.zl.ai.gladosclaw.memory.DreamDiaryStore(config.getWorkspacePath());
    }

    /** 可选请求体：为空或非法 JSON 时返回 null，不把空体当成错误。 */
    private JsonNode readOptionalJson(HttpExchange exchange) {
        try {
            String body = WebUtils.readRequestBodyLimited(exchange);
            if (body == null || body.isBlank()) return null;
            return WebUtils.MAPPER.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 结构化日记的 JSON 序列化。
     *
     * <p>不直接 {@code valueToTree}：{@code WebUtils.MAPPER} 未注册 JavaTimeModule，
     * 直接序列化 {@code Instant} 会抛异常；这里显式把时间写成 ISO 字符串。</p>
     */
    private ObjectNode diaryToJson(com.zl.ai.gladosclaw.memory.diary.DailyDiary diary,
                                   Map<String, String> exclusions,
                                   Map<String, Boolean> sourceAvailability) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        if (diary == null) return node;
        node.put("date", diary.getDate());
        node.put("timezone", diary.getTimezone());
        node.put("version", diary.getVersion());
        node.put("status", diary.getStatus());
        node.put("generatedAt", diary.getGeneratedAt() == null
                ? null : diary.getGeneratedAt().toString());
        node.put("sourceScope", diary.getSourceScope());
        node.put("contentHash", diary.getContentHash());
        node.put("configVersion", diary.getConfigVersion());
        node.put("dreamSectionStatus", diary.getDreamSectionStatus());
        node.put("dreamSectionError", diary.getDreamSectionError());
        node.put("message", diary.getMessage());
        node.put("manual", diary.isManual());
        node.put("coveredSessionCount", diary.coveredSessionCount());
        node.put("excludedSessionCount", diary.excludedSessionCount());
        node.set("sourceSessionIds", WebUtils.MAPPER.valueToTree(diary.sourceSessionIds()));
        node.set("sources", WebUtils.MAPPER.valueToTree(diary.getSources()));
        node.set("topics", WebUtils.MAPPER.valueToTree(diary.getTopics()));
        node.set("decisions", WebUtils.MAPPER.valueToTree(diary.getDecisions()));
        node.set("preferences", WebUtils.MAPPER.valueToTree(diary.getPreferences()));
        node.set("reflections", WebUtils.MAPPER.valueToTree(diary.getReflections()));
        node.set("followUps", WebUtils.MAPPER.valueToTree(diary.getFollowUps()));
        node.set("exclusions", WebUtils.MAPPER.valueToTree(exclusions == null ? Map.of() : exclusions));
        node.set("sourceAvailability", WebUtils.MAPPER.valueToTree(
                sourceAvailability == null ? Map.of() : sourceAvailability));
        return node;
    }

    /** FR-DR-R08：回填/重置/回滚端点（三项操作均不直接修改 MEMORY.md）。 */
    private void handleBackfill(HttpExchange exchange, String path, MemoryStore store, String cors)
            throws IOException {
        var service = new com.zl.ai.gladosclaw.memory.GroundedBackfillService(store,
                new com.zl.ai.gladosclaw.memory.DreamDiaryStore(config.getWorkspacePath()),
                config.getWorkspacePath());
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        boolean stageShortTerm = body != null && body.path("stageShortTerm").asBoolean(false);
        Map<String, Object> result;
        if ((WebUtils.API_MEMORY + "/backfill").equals(path)) {
            result = service.backfill(stageShortTerm);
        } else if ((WebUtils.API_MEMORY + "/backfill/reset").equals(path)) {
            result = service.reset();
        } else if ((WebUtils.API_MEMORY + "/backfill/rollback").equals(path)) {
            result = service.rollback();
        } else if ((WebUtils.API_MEMORY + "/backfill/preview").equals(path)) {
            // DR-10：先预览后确认
            String operation = body != null ? body.path("operation").asText("backfill") : "backfill";
            result = service.preview(operation);
        } else {
            WebUtils.sendNotFound(exchange, cors);
            return;
        }
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(result), cors);
    }

    /** DR-08：优化结果分阶段说明——已分析、生成建议（待确认）、已采用（活跃）、配置是否自动应用。
     * 与 SOUL/梦境长期记忆分开统计，不混用"系统进化完成"。
     */
    private ObjectNode buildOptimizationSection(AgentRuntime runtime, MemoryActorScope scope) {
        ObjectNode section = WebUtils.MAPPER.createObjectNode();
        var evolution = config.getAgent() == null ? null : config.getAgent().getEvolution();
        boolean enabled = evolution != null && evolution.isPromptOptimizationEnabled();
        section.put("enabled", enabled);
        boolean autoApply = evolution != null && evolution.isAutoApplyOptimization();
        section.put("autoApplyOptimization", autoApply);
        section.put("note", autoApply
                ? "已启用自动采用：符合阈值的优化会自动生效。"
                : "未启用自动采用：系统会生成优化建议，等待你确认后才生效（这是配置行为，不是运行失败）。");

        var optimizer = runtime == null ? null : runtime.getPromptOptimizer();
        if (optimizer == null) {
            section.put("available", false);
            section.put("pendingSuggestions", 0);
            section.put("activeOptimization", false);
            return section;
        }
        section.put("available", true);
        // 优化建议来自共享系统提示词：隔离角色不暴露全局计数/统计（fail closed，§4.1 P0）
        boolean contentVisible = scope.canSeeShared();
        section.put("pendingSuggestions", contentVisible ? optimizer.getPendingVariants().size() : 0);
        section.put("activeOptimization", contentVisible && optimizer.hasActiveOptimization());
        if (contentVisible) {
            String active = optimizer.getActiveOptimization();
            section.put("activeOptimizationPreview",
                    active == null ? "" : active.substring(0, Math.min(200, active.length())));
        } else {
            section.put("activeOptimizationPreview", "");
        }
        if (contentVisible) {
            section.set("stats", WebUtils.MAPPER.valueToTree(optimizer.getStats()));
        } else {
            section.set("stats", WebUtils.MAPPER.createObjectNode());
        }
        ArrayNode variants = WebUtils.MAPPER.createArrayNode();
        if (contentVisible) {
            for (var variant : optimizer.getVariants()) {
                ObjectNode item = WebUtils.MAPPER.createObjectNode();
                item.put("id", variant.id);
                item.put("score", variant.score);
                item.put("createdAt", variant.createdAt == null ? null : variant.createdAt.toString());
                item.put("state", variant.metadata == null ? "PENDING"
                        : String.valueOf(variant.metadata.getOrDefault("state", "PENDING")));
                variants.add(item);
            }
        }
        section.set("variants", variants);
        return section;
    }

    /** DR-03/12：候选序列化，附来源与信任说明供页面展示。 */
    private ArrayNode candidatesArray(List<MemoryEntry> entries) {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (MemoryEntry entry : entries) {
            ObjectNode item = WebUtils.MAPPER.createObjectNode();
            item.put("id", entry.getId());
            item.put("content", entry.getContent());
            item.put("importance", entry.getImportance());
            item.put("score", entry.computeScore());
            item.put("recallCount", entry.getRecallCount());
            item.put("uniqueQueries", entry.getUniqueQueryCount());
            item.put("origin", entry.getOrigin() == null ? "UNKNOWN" : entry.getOrigin().name());
            item.put("sessionKind", entry.getSessionKind() == null ? "UNKNOWN" : entry.getSessionKind().name());
            item.put("source", entry.getSource());
            item.set("tags", WebUtils.MAPPER.valueToTree(entry.getTags()));
            result.add(item);
        }
        return result;
    }
}
