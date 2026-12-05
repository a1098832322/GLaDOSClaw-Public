package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityAuditLedger;
import com.zl.ai.gladosclaw.security.ApprovalPolicyEngine;
import com.zl.ai.gladosclaw.security.ApprovalAuditLedger;
import com.zl.ai.gladosclaw.security.ApprovalCardSanitizer;
import com.zl.ai.gladosclaw.security.CommandRiskClassifier;
import com.zl.ai.gladosclaw.security.CommandRuleMatcher;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityGuard;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.List;

/** Web API used by the main chat to display and resolve security approvals. */
public final class SecurityApprovalHandler {
    private final Config config;
    private final SecurityMiddleware security;
    private final SecurityApprovalService approvals;
    private final SecurityGuard guard;
    /** 晚绑定团队注册表，用于团队范围查询的成员可见性校验。 */
    private volatile TeamRegistry teamRegistry;

    public SecurityApprovalHandler(Config config, SecurityMiddleware security,
                                   SecurityApprovalService approvals) {
        this(config, security, approvals, null);
    }

    public SecurityApprovalHandler(Config config, SecurityMiddleware security,
                                   SecurityApprovalService approvals, SecurityGuard guard) {
        this.config = config;
        this.security = security;
        this.approvals = approvals;
        this.guard = guard;
    }

    /** 注入团队注册表，使审批/审计查询能校验团队可见性（在团队注册完成后晚绑定）。 */
    public void setTeamRegistry(TeamRegistry teamRegistry) {
        this.teamRegistry = teamRegistry;
    }

    /** 团队可见性：复用 {@link TeamHandler#canAccessTeam} 的成员归属判定。 */
    private boolean canViewTeam(String username, String teamId) {
        TeamRegistry registry = this.teamRegistry;
        if (registry == null) return false;
        return TeamHandler.canAccessTeam(registry.get(teamId), username, config);
    }

    private static String actorOf(SecurityApprovalService.PendingApproval approval) {
        return approval.operation == null ? "" : approval.operation.actorId();
    }

    /** 计算当前 actor 可见的团队集合（用于缺 teamId 时的默认过滤）。 */
    private java.util.Set<String> visibleTeams(String username) {
        java.util.Set<String> teams = new java.util.HashSet<>();
        TeamRegistry registry = this.teamRegistry;
        if (registry == null) return teams;
        for (TeamDefinition team : registry.listAll()) {
            if (canViewTeam(username, team.getId())) teams.add(team.getId());
        }
        return teams;
    }

    /** 审批/审计/待核实记录的团队可见性过滤（缺 teamId 默认按 actor 可见团队；显式 teamId 严格相等）。 */
    private boolean isVisibleApproval(String username, String approvalTeamId, String approvalActor,
                                      boolean unrestricted, java.util.Set<String> visibleTeams, String teamFilter) {
        boolean filtered = teamFilter != null && !teamFilter.isBlank();
        if (filtered) return teamFilter.equals(approvalTeamId);
        if (unrestricted) return true;
        if (approvalTeamId == null || approvalTeamId.isBlank()) {
            // 无团队归属的历史/主对话记录：仅本人可见（actor 为空视为无法归属，仍放行本人会话内）。
            return approvalActor == null || approvalActor.isBlank() || username.equals(approvalActor);
        }
        return visibleTeams.contains(approvalTeamId);
    }

    /** 对象级团队/actor 校验：空团队仅本人或不受限；否则需成员可见。 */
    private boolean canResolveApproval(String username, SecurityApprovalService.PendingApproval approval) {
        String teamId = approval.teamId == null ? "" : approval.teamId;
        if (teamId.isBlank()) {
            if (OperatorAuthorization.allowedAgents(config, username).isEmpty()) return true;
            String actor = actorOf(approval);
            return actor.isBlank() || username.equals(actor);
        }
        return canViewTeam(username, teamId);
    }

    /** 授权撤销的对象级团队/owner 校验（与 resultGrants 的可见性规则一致）。 */
    private boolean canRevokeGrant(String username, SecurityApprovalService.AuthorizationGrant grant) {
        String teamId = grant.teamId == null ? "" : grant.teamId;
        if (teamId.isBlank()) {
            if (OperatorAuthorization.allowedAgents(config, username).isEmpty()) return true;
            return username.equals(grant.actor) || username.equals(grant.sessionKey)
                    || (grant.sessionKey != null && grant.sessionKey.startsWith(username + ":"));
        }
        return canViewTeam(username, teamId);
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String cors = config.getGateway().getCorsOrigin();
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && "/api/security/approvals/replay".equals(path)) {
            // N-19：按 root 的脱敏审计回放与审批风暴效果量化（需 operator.audit）。
            String username = security.currentUsername(exchange);
            if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.AUDIT)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.replay", username, path, "missing scope");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 operator.audit 权限"), cors);
                return;
            }
            String root = query(exchange, "rootExecutionId");
            if (root == null || root.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("rootExecutionId 是必需的"), cors);
                return;
            }
            String policyVersion = query(exchange, "policyVersion");
            try {
                com.zl.ai.gladosclaw.security.ApprovalStormReplay.ReplayResult replay =
                        com.zl.ai.gladosclaw.security.ApprovalStormReplay.replay(
                                approvals.getAuditLedger().events(), root, policyVersion);
                ObjectNode response = WebUtils.MAPPER.createObjectNode();
                response.put("rootExecutionId", replay.rootExecutionId());
                response.put("policyVersion", replay.policyVersion());
                response.set("counts", WebUtils.MAPPER.valueToTree(replay.counts()));
                response.set("decisions", WebUtils.MAPPER.valueToTree(replay.decisions()));
                response.set("timeline", WebUtils.MAPPER.valueToTree(replay.timeline()));
                response.put("totalSamples", replay.totalSamples());
                response.put("includedSamples", replay.includedSamples());
                response.set("excludedSamples", WebUtils.MAPPER.valueToTree(replay.excludedSamples()));
                response.set("notes", WebUtils.MAPPER.valueToTree(replay.notes()));
                WebUtils.sendJson(exchange, 200, response, cors);
            } catch (IllegalArgumentException rejected) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(rejected.getMessage()), cors);
            }
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && "/api/security/policy/preview".equals(path)) {
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            OperationDescriptor operation = descriptorFrom(body.path("operation"));
            ApprovalPolicyEngine.PolicyDecision decision = guard == null
                    ? new ApprovalPolicyEngine(null).evaluate(operation)
                    : guard.previewApproval(operation);
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.put("decision", decision.decision().name());
            response.put("reasonCode", decision.reasonCode());
            response.put("matchedRule", decision.matchedRule());
            response.put("authoritative", false);
            response.set("unverifiedFields", WebUtils.MAPPER.valueToTree(java.util.List.of(
                    "withinWorkspace", "scopeUnverifiable", "identity")));
            response.put("effectiveMode", decision.effectiveMode().name());
            ArrayNode previewHits = response.putArray("matchedRules");
            for (CommandRuleMatcher.RuleHit hit : decision.matchedRules()) {
                ObjectNode node = previewHits.addObject();
                node.put("ruleId", hit.ruleId());
                node.put("ruleName", hit.ruleName());
                node.put("matchedText", com.zl.ai.gladosclaw.security.ApprovalCardSanitizer.command(hit.matchedText()));
            }
            response.set("requiredCapabilities", WebUtils.MAPPER.valueToTree(decision.requiredCapabilities()));
            response.set("blockedBy", WebUtils.MAPPER.valueToTree(decision.blockedBy()));
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        // 本地测试匹配（§7.2）：只分析输入，不执行命令、不调用模型。
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && "/api/security/rules/preview".equals(path)) {
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String command = body.path("command").asText("");
            List<AgentSecurityConfig.CommandRule> rules = parseRules(body.path("rules"));
            List<CommandRuleMatcher.RuleHit> hits = CommandRuleMatcher.preview(command, rules);
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            ArrayNode hitNodes = response.putArray("matchedRules");
            for (CommandRuleMatcher.RuleHit hit : hits) {
                ObjectNode node = hitNodes.addObject();
                node.put("ruleId", hit.ruleId());
                node.put("ruleName", hit.ruleName());
                node.put("executable", hit.executable());
                node.put("matchedText", ApprovalCardSanitizer.command(hit.matchedText()));
            }
            response.put("classification", CommandRiskClassifier.classify(command).name());
            response.put("inlineInterpreter", CommandRiskClassifier.hasInlineInterpreter(command));
            response.put("executed", false);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        // 审计模型连接测试：由用户主动触发，最小无敏感输入（§8.1）。
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && "/api/security/audit-ai/probe".equals(path)) {
            String username = security.currentUsername(exchange);
            if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.APPROVALS)) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少审批权限"), cors);
                return;
            }
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            String model = body.path("model").asText("").trim();
            ModelProbeService.ProbeResult probe = new ModelProbeService(config).probe(model);
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.put("ok", probe.ok());
            response.put("model", probe.model());
            response.put("provider", probe.provider());
            response.put("latencyMs", probe.latencyMs());
            response.put("responsePreview", probe.responsePreview());
            response.put("errorCode", probe.errorCode());
            response.put("message", probe.message());
            WebUtils.sendJson(exchange, probe.ok() ? 200 : 502, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && "/api/security/approvals/grants".equals(path)) {
            String username = security.currentUsername(exchange);
            boolean global = OperatorAuthorization.hasScope(config, username, OperatorScopes.AUDIT);
            ArrayNode result = resultGrants(username, global);
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("grants", result);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && "/api/security/approvals/audit".equals(path)) {
            String username = security.currentUsername(exchange);
            boolean global = OperatorAuthorization.hasScope(config, username, OperatorScopes.AUDIT);
            ApprovalAuditLedger ledger = approvals.getAuditLedger();
            // 团队范围筛选：非成员不可按 teamId 查询（不可见团队不泄露存在性）。
            String teamFilter = query(exchange, "teamId");
            if (teamFilter != null && !teamFilter.isBlank() && !canViewTeam(username, teamFilter)) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权查看该团队审计记录"), cors);
                return;
            }
            // 按时间/主体/任务/规则/决策/审批方式/模型/团队筛选（§9.2）；普通用户只能看自己的记录。
            SecurityAuditLedger.AuditQuery query = new SecurityAuditLedger.AuditQuery(
                    queryLong(exchange, "from"), queryLong(exchange, "to"),
                    query(exchange, "actor"), query(exchange, "sessionKey"),
                    query(exchange, "rule"), query(exchange, "decision"),
                    query(exchange, "model"), query(exchange, "toolId"),
                    query(exchange, "approvalType"), teamFilter);
            List<ApprovalAuditLedger.ApprovalAuditEvent> events = new java.util.ArrayList<>();
            for (ApprovalAuditLedger.ApprovalAuditEvent event : global
                    ? ledger.events() : ledger.eventsFor(username)) {
                if (matchesAuditQuery(event, query)) events.add(event);
            }
            String operationId = query(exchange, "operationId");
            if (operationId != null && !operationId.isBlank()) {
                events.removeIf(event -> !operationId.equals(event.operationId())
                        && !operationId.equals(event.approvalId()));
            }
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("metrics", WebUtils.MAPPER.valueToTree(global
                    ? ledger.metrics() : ledger.metricsFor(username)));
            response.set("events", WebUtils.MAPPER.valueToTree(events));
            response.set("filters", WebUtils.MAPPER.valueToTree(java.util.Map.of(
                    "from", String.valueOf(query.from() == null ? "" : query.from()),
                    "to", String.valueOf(query.to() == null ? "" : query.to()),
                    "actor", query.actor(), "sessionKey", query.sessionKey(),
                    "rule", query.rule(), "decision", query.decision(),
                    "model", query.model(), "toolId", query.toolId(),
                    "approvalType", query.approvalType())));
            if (global) {
                response.set("health", WebUtils.MAPPER.valueToTree(ledger.health()));
                response.set("alerts", WebUtils.MAPPER.valueToTree(ledger.alerts()));
            }
            response.put("scope", global ? OperatorScopes.AUDIT : "self");
            response.put("retentionDays", SecurityAuditLedger.DEFAULT_RETENTION_DAYS);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && path.startsWith("/api/security/approvals/") && path.endsWith("/diff")) {
            String id = path.substring("/api/security/approvals/".length(), path.length() - "/diff".length());
            String token = query(exchange, "token");
            String username = security.currentUsername(exchange);
            if (token != null && !token.isBlank()) {
                String diff = approvals.consumeDiffDownload(token, username);
                if (diff == null) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("下载不存在、已过期或无权访问"), cors);
                } else {
                    exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, WebUtils.CONTENT_TYPE_PLAIN);
                    exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, "no-store");
                    byte[] bytes = diff.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var output = exchange.getResponseBody()) { output.write(bytes); }
                }
            } else {
                String downloadToken = approvals.createDiffDownload(id, username);
                if (downloadToken == null) {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("审批卡没有可下载的完整 diff"), cors);
                } else {
                    ObjectNode response = WebUtils.MAPPER.createObjectNode();
                    response.put("token", downloadToken);
                    response.put("expiresInSeconds", 600);
                    response.put("downloadPath", "/api/security/approvals/" + id + "/diff?token=" + downloadToken);
                    WebUtils.sendJson(exchange, 200, response, cors);
                }
            }
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && path.startsWith("/api/security/approvals/grants/")
                && path.endsWith("/revoke")) {
            String prefix = "/api/security/approvals/grants/";
            String id = path.substring(prefix.length(), path.length() - "/revoke".length());
            String username = security.currentUsername(exchange);
            if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.APPROVALS)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.grant.revoke", username, id, "missing scope");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少审批权限"), cors);
                return;
            }
            SecurityApprovalService.AuthorizationGrant grant = approvals.getGrant(id);
            if (grant == null || grant.isRevoked() || !canRevokeGrant(username, grant)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.grant.revoke", username, id,
                        (grant == null || grant.isRevoked()) ? "NOT_FOUND" : "TEAM_NOT_VISIBLE");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("授权不存在或已失效"), cors);
                return;
            }
            boolean ok = approvals.revokeGrantAuthorized(id, username, grant.teamId);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("授权已撤销") : WebUtils.errorJson("授权不存在或已失效"), cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && "/api/security/approvals".equals(path)) {
            String username = security.currentUsername(exchange);
            if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.READ)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approvals.list", username, path, "missing operator.read");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权查看审批"), cors);
                return;
            }
            // 受控团队范围筛选：缺 teamId 时默认按当前 actor 可见团队过滤；显式 teamId 仍需成员可见。
            String teamFilter = WebUtils.queryParam(exchange, "teamId");
            if (teamFilter != null && !teamFilter.isBlank() && !canViewTeam(username, teamFilter)) {
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权查看该团队审批"), cors);
                return;
            }
            boolean unrestricted = OperatorAuthorization.allowedAgents(config, username).isEmpty();
            java.util.Set<String> visibleTeams = visibleTeams(username);
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            for (SecurityApprovalService.PendingApproval p : approvals.getPending()) {
                if (!isVisibleApproval(username, p.teamId, actorOf(p), unrestricted, visibleTeams, teamFilter)) {
                    continue;
                }
                ObjectNode node = result.addObject();
                node.put("id", p.id);
                node.put("sessionKey", p.sessionKey);
                node.put("permission", p.permission);
                node.put("justification", p.justification);
                node.put("command", com.zl.ai.gladosclaw.security.ApprovalCardSanitizer.command(p.command));
                node.put("workingDirectory", com.zl.ai.gladosclaw.security.ApprovalCardSanitizer.text(p.workingDirectory, 2048));
                node.put("rootExecutionId", p.rootExecutionId);
                node.put("requestExecutionId", p.requestExecutionId);
                node.put("teamId", p.teamId);
                node.put("requestCount", p.requestCount());
                node.put("status", p.status().name());
                node.put("approvalPaused", approvals.isApprovalPaused(p.rootExecutionId));
                node.put("writeAccess", p.writeAccess);
                node.put("createdAt", p.createdAt);
                if (p.operation != null) {
                    node.put("operationKind", p.operation.operationKind().name());
                    // 卡片必须显示真实动作：注册级能力说不清 list 与 install 的差别。
                    node.put("action", p.operation.action());
                    node.set("canonicalPaths", WebUtils.MAPPER.valueToTree(p.operation.canonicalPaths()));
                    node.set("requiredCapabilities", WebUtils.MAPPER.valueToTree(p.operation.requiredActions()));
                    node.put("operationFingerprint", p.operation.fingerprint());
                    node.put("risk", p.operation.risk().name());
                    node.put("actorId", p.operation.actorId());
                    node.put("tenantId", p.operation.tenantId());
                    node.put("projectId", p.operation.projectId());
                    node.put("sessionId", p.operation.sessionId());
                    node.put("expiresAt", p.createdAt + approvals.getTimeoutMillis());
                    node.put("effectScope", p.operation.effectScope());
                    node.put("sandboxAvailable", p.operation.sandboxAvailable());
                    boolean dangerous = p.operation.risk() == OperationDescriptor.Risk.HIGH
                            || p.operation.risk() == OperationDescriptor.Risk.CRITICAL
                            || p.operation.delete()
                            || p.operation.externalSideEffect()
                            || !p.operation.networkTargets().isEmpty()
                            || "production".equalsIgnoreCase(p.operation.effectScope())
                            || "host".equalsIgnoreCase(p.operation.effectScope());
                    node.put("sessionScopeAllowed", !dangerous);
                    node.put("turnScopeAllowed", approvals.isTurnDelegationAllowed(p));
                    node.set("argv", WebUtils.MAPPER.valueToTree(p.operation.argv()));
                    node.set("networkTargets", WebUtils.MAPPER.valueToTree(p.operation.networkTargets()));
                    node.put("externalSideEffect", p.operation.externalSideEffect());
                    node.put("scriptHash", p.operation.scriptHash());
                    node.put("withinWorkspace", p.operation.withinWorkspace());
                    node.put("scopeUnverifiable", p.operation.scopeUnverifiable());
                    node.put("reasonDetail", ApprovalCardSanitizer.text(p.reasonDetail, 2048));
                    ArrayNode ruleNodes = node.putArray("matchedRules");
                    for (CommandRuleMatcher.RuleHit hit : p.matchedRules) {
                        ObjectNode ruleNode = ruleNodes.addObject();
                        ruleNode.put("ruleId", hit.ruleId());
                        ruleNode.put("ruleName", hit.ruleName());
                        ruleNode.put("matchedText", ApprovalCardSanitizer.command(hit.matchedText()));
                    }
                    if (p.aiVerdict != null) {
                        ObjectNode audit = node.putObject("auditAi");
                        audit.put("decision", p.aiVerdict.decision().name());
                        audit.put("riskLevel", p.aiVerdict.riskLevel());
                        audit.put("summary", ApprovalCardSanitizer.text(p.aiVerdict.summary(), 1024));
                        audit.put("model", p.aiVerdict.model());
                        audit.put("errorCode", p.aiVerdict.errorCode());
                        audit.set("reasonCodes", WebUtils.MAPPER.valueToTree(p.aiVerdict.reasonCodes()));
                        audit.set("matchedRisks", WebUtils.MAPPER.valueToTree(p.aiVerdict.matchedRisks()));
                        audit.set("uncertainties", WebUtils.MAPPER.valueToTree(p.aiVerdict.uncertainties()));
                    }
                    // 审计中只对仍处于 AUDITING 状态的卡片成立（§11.2）：
                    // 终态卡片不会再更新，不能一直显示"正在安全审计"。
                    node.put("auditPending", false);
                node.put("policyVersion", approvals.getPolicyVersion());
                    if (p.preview != null) {
                        node.put("inlineDiff", p.preview.inlineDiff());
                        node.put("diffInline", p.preview.inline());
                        node.put("diffFileCount", p.preview.fileCount());
                        node.put("diffAddedLines", p.preview.addedLines());
                        node.put("diffRemovedLines", p.preview.removedLines());
                        node.put("diffSha256", p.preview.sha256());
                        node.put("diffBinary", p.preview.binary());
                        node.put("diffBinaryType", p.preview.binaryType());
                        node.put("diffBytes", p.preview.bytes());
                        node.put("fullDiffAvailable", !p.preview.fullDiff().isEmpty());
                    }
                    ArrayNode notGranted = node.putArray("wouldNotGrant");
                    notGranted.add("宿主完整访问");
                    notGranted.add("其他项目或未列明路径");
                    notGranted.add("未列明的网络目标和外部发送");
                }
            }
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.set("approvals", result);
            // 审计进行中的操作：UI 显示"正在安全审计"，不先弹人工卡再撤销（§8.4）。
            ArrayNode auditing = WebUtils.MAPPER.createArrayNode();
            for (SecurityApprovalService.AuditInFlight inFlight : approvals.getAuditsInFlight()) {
                if (!isVisibleApproval(username, inFlight.teamId(), inFlight.actorId(), unrestricted, visibleTeams, teamFilter)) {
                    continue;
                }
                ObjectNode node = auditing.addObject();
                node.put("operationId", inFlight.operationId());
                node.put("sessionKey", inFlight.sessionKey());
                node.put("toolId", inFlight.toolId());
                node.put("command", ApprovalCardSanitizer.command(inFlight.summary()));
                node.put("startedAt", inFlight.startedAt());
                node.put("actorId", inFlight.actorId());
                node.put("rootExecutionId", inFlight.rootExecutionId());
                node.put("teamId", inFlight.teamId());
            }
            response.set("auditing", auditing);
            // N-04：重启时崩溃在已批准/执行中的操作——"待核实"记录，随卡片列表下发。
            ArrayNode verifications = WebUtils.MAPPER.createArrayNode();
            for (SecurityApprovalService.PendingApproval verification : approvals.getPendingVerifications()) {
                if (!isVisibleApproval(username, verification.teamId, actorOf(verification), unrestricted, visibleTeams, teamFilter)) {
                    continue;
                }
                ObjectNode node = verifications.addObject();
                node.put("id", verification.id);
                node.put("sessionKey", verification.sessionKey);
                node.put("permission", verification.permission);
                node.put("justification", verification.justification);
                node.put("command", ApprovalCardSanitizer.command(verification.command));
                node.put("rootExecutionId", verification.rootExecutionId);
                node.put("status", verification.status().name());
                node.put("createdAt", verification.createdAt);
                if (verification.operation != null) {
                    node.put("toolId", verification.operation.toolId());
                    node.put("operationFingerprint", verification.operation.fingerprint());
                    node.put("operationKind", verification.operation.operationKind().name());
                }
            }
            response.set("pendingVerifications", verifications);
            WebUtils.sendJson(exchange, 200, response, cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && path.startsWith("/api/security/approvals/verifications/")) {
            // N-04：用户知悉一条待核实记录（不代表确认执行成功）。
            String id = path.substring("/api/security/approvals/verifications/".length());
            String username = security.currentUsername(exchange);
            if (!OperatorAuthorization.hasScope(config, username, OperatorScopes.APPROVALS)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.verification.ack", username, id, "missing scope");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少审批权限"), cors);
                return;
            }
            SecurityApprovalService.PendingApproval verification = approvals.getVerification(id);
            if (verification == null || !canResolveApproval(username, verification)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.verification.ack", username, id,
                        verification == null ? "NOT_FOUND" : "TEAM_NOT_VISIBLE");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("待核实记录不存在"), cors);
                return;
            }
            boolean ok = approvals.acknowledgeVerification(id, username, verification.teamId);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("已记录知悉") : WebUtils.errorJson("待核实记录不存在"), cors);
            return;
        }
        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && path.startsWith("/api/security/approvals/")) {
            String id = path.substring("/api/security/approvals/".length());
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            boolean approved = body.path("approved").asBoolean(false);
            String resolver = security.currentUsername(exchange);
            String expectedPolicyVersion = body.path("policyVersion").asText(approvals.getPolicyVersion());
            String scopeValue = body.path("scope").asText("ONCE");
            SecurityApprovalService.ApprovalScope scope;
            try {
                scope = SecurityApprovalService.ApprovalScope.valueOf(scopeValue);
            } catch (IllegalArgumentException e) {
                scope = SecurityApprovalService.ApprovalScope.ONCE;
            }
            if (!OperatorAuthorization.hasScope(config, resolver, OperatorScopes.APPROVALS)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.resolve", resolver, id, "missing scope");
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少审批权限"), cors);
                return;
            }
            SecurityApprovalService.PendingApproval approval = approvals.getPending(id);
            if (approval == null || !canResolveApproval(resolver, approval)) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "security.approval.resolve", resolver, id,
                        approval == null ? "NOT_FOUND" : "TEAM_NOT_VISIBLE");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("审批不存在、已处理或策略版本已变化"), cors);
                return;
            }
            boolean ok = approvals.resolveAs(id, approved, scope, resolver, expectedPolicyVersion, approval.teamId);
            WebUtils.sendJson(exchange, ok ? 200 : 409,
                    ok ? WebUtils.successJson("审批已处理") : WebUtils.errorJson("审批不存在、已处理或策略版本已变化"), cors);
            return;
        }
        WebUtils.sendNotFound(exchange, cors);
    }

    private ArrayNode resultGrants(String username, boolean global) {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (SecurityApprovalService.AuthorizationGrant grant : approvals.getGrants()) {
            if (!global) {
                boolean ownGrant = username.equals(grant.actor)
                        || username.equals(grant.sessionKey)
                        || (grant.sessionKey != null && grant.sessionKey.startsWith(username + ":"));
                String teamId = grant.teamId == null ? "" : grant.teamId;
                if (!ownGrant && (teamId.isBlank() || !canViewTeam(username, teamId))) continue;
            }
            ObjectNode node = result.addObject();
            node.put("grantId", grant.grantId);
            node.put("actor", grant.actor);
            node.put("tenantId", grant.tenantId);
            node.put("projectId", grant.projectId);
            node.put("sessionKey", grant.sessionKey);
            node.put("rootExecutionId", grant.rootExecutionId);
            node.put("resource", grant.resource);
            node.set("actions", WebUtils.MAPPER.valueToTree(grant.actions));
            node.put("networkScope", grant.networkScope);
            node.put("expiresAt", grant.expiresAt);
            node.put("budgetTokens", grant.budgetTokens);
            node.put("policyVersion", grant.policyVersion);
            node.put("scope", grant.scope);
            node.put("operationFingerprint", grant.operationFingerprint);
            node.put("scriptHash", grant.scriptHash);
            node.put("grantType", grant.grantType);
            node.put("capabilityScope", grant.capabilityScope);
            node.put("teamId", grant.teamId);
            node.put("createdAt", grant.createdAt);
            node.put("revoked", grant.isRevoked());
            node.put("expired", grant.expiresAt <= System.currentTimeMillis());
        }
        return result;
    }

    private static List<AgentSecurityConfig.CommandRule> parseRules(JsonNode node) {
        if (node == null || !node.isArray()) return AgentSecurityConfig.defaultCommandRules();
        List<AgentSecurityConfig.CommandRule> rules = new java.util.ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isObject()) continue;
            String pattern = item.path("pattern").asText("").trim();
            if (pattern.isEmpty()) continue;
            AgentSecurityConfig.RuleMatchType matchType;
            try {
                matchType = AgentSecurityConfig.RuleMatchType.valueOf(
                        item.path("matchType").asText("EXECUTABLE"));
            } catch (IllegalArgumentException invalid) {
                matchType = AgentSecurityConfig.RuleMatchType.EXECUTABLE;
            }
            rules.add(new AgentSecurityConfig.CommandRule(
                    item.path("id").asText(""), item.path("name").asText(""),
                    item.path("enabled").asBoolean(true), matchType, pattern,
                    item.path("description").asText(""), item.path("revision").asInt(1)));
        }
        return rules;
    }

    private static OperationDescriptor descriptorFrom(JsonNode node) {
        OperationDescriptor.OperationKind kind;
        try {
            kind = OperationDescriptor.OperationKind.valueOf(node.path("operationKind").asText("UNKNOWN"));
        } catch (IllegalArgumentException e) {
            kind = OperationDescriptor.OperationKind.UNKNOWN;
        }
        OperationDescriptor.Risk risk;
        try {
            risk = OperationDescriptor.Risk.valueOf(node.path("risk").asText("UNKNOWN"));
        } catch (IllegalArgumentException e) {
            risk = OperationDescriptor.Risk.UNKNOWN;
        }
        java.util.List<String> paths = readStrings(node.path("canonicalPaths"));
        java.util.List<String> argv = readStrings(node.path("argv"));
        java.util.List<String> networks = readStrings(node.path("networkTargets"));
        return OperationDescriptor.builder(node.path("toolId").asText("preview"), kind)
                .paths(paths).argv(argv).networkTargets(networks)
                .read(node.path("read").asBoolean(false)).write(node.path("write").asBoolean(false))
                .delete(node.path("delete").asBoolean(false))
                .executableIdentity(node.path("executableIdentity").asText(""))
                .cwd(node.path("cwd").asText(""))
                .externalSideEffect(node.path("externalSideEffect").asBoolean(false))
                .scriptHash(node.path("scriptHash").asText(""))
                .risk(risk).effectScope(node.path("effectScope").asText("workspace"))
                .withinWorkspace(node.path("withinWorkspace").asBoolean(true))
                .sandboxAvailable(node.path("sandboxAvailable").asBoolean(false))
                .hardDeny(node.path("hardDeny").asBoolean(false)).build();
    }

    private static java.util.List<String> readStrings(JsonNode node) {
        if (!node.isArray()) return java.util.List.of();
        java.util.List<String> result = new java.util.ArrayList<>();
        node.forEach(value -> { if (value.isTextual() && !value.asText().isBlank()) result.add(value.asText()); });
        return result;
    }

    /** Applies the audit query filters without leaking another actor's records. */
    private static boolean matchesAuditQuery(ApprovalAuditLedger.ApprovalAuditEvent event,
                                             SecurityAuditLedger.AuditQuery query) {
        if (query.from() != null && event.timestamp() < query.from()) return false;
        if (query.to() != null && event.timestamp() > query.to()) return false;
        if (!query.actor().isEmpty() && !event.actor().contains(query.actor())) return false;
        if (!query.sessionKey().isEmpty() && !event.sessionKey().contains(query.sessionKey())) return false;
        if (!query.rule().isEmpty() && !event.matchedRule().contains(query.rule())) return false;
        if (!query.decision().isEmpty()
                && !event.decision().toUpperCase(java.util.Locale.ROOT).equals(query.decision())) return false;
        if (!query.model().isEmpty() && !event.preset().contains(query.model())) return false;
        if (!query.toolId().isEmpty() && !event.toolId().equals(query.toolId())) return false;
        if (!SecurityAuditLedger.matchesApprovalType(event, query.approvalType())) return false;
        if (!query.teamId().isEmpty() && !query.teamId().equals(event.teamId())) return false;
        return true;
    }

    private static Long queryLong(HttpExchange exchange, String name) {
        String raw = query(exchange, name);
        if (raw == null || raw.isBlank()) return null;
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static String query(HttpExchange exchange, String name) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) return null;
        for (String pair : raw.split("&")) {
            String[] pieces = pair.split("=", 2);
            if (pieces.length == 2 && name.equals(java.net.URLDecoder.decode(pieces[0], java.nio.charset.StandardCharsets.UTF_8))) {
                return java.net.URLDecoder.decode(pieces[1], java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
