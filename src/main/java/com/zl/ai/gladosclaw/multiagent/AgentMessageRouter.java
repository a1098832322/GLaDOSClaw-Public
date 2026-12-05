package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Validates and enqueues one agent-to-agent message. */
final class AgentMessageRouter {
    private static final int MAX_HOP_COUNT = 5;
    private static final Set<String> TEAM_EVENT_TYPES = Set.of(
            "USER_REQUEST", "TASK_DISPATCH", "TASK_RESULT", "QUESTION", "ANSWER", "STATUS_UPDATE", "CONTROL",
            "LEADER_ELECTION", "SCORE_TASK");
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent.routing");

    private final AgentRegistry agents;
    private final TeamRegistry teams;
    private final AgentMessageQueue queue;
    private final Supplier<String> teamIdSupplier;
    private final Supplier<String> rootRequestIdSupplier;
    private final Function<AgentMessageQueue.QueuedMessage, Boolean> admission;
    private final Supplier<Map<String, String>> inboundMetadataSupplier;

    AgentMessageRouter(AgentRegistry agents, AgentMessageQueue queue, Supplier<String> teamIdSupplier) {
        this(agents, null, queue, teamIdSupplier, () -> null, null, null);
    }

    AgentMessageRouter(AgentRegistry agents, TeamRegistry teams, AgentMessageQueue queue,
                       Supplier<String> teamIdSupplier, Supplier<String> rootRequestIdSupplier,
                       Function<AgentMessageQueue.QueuedMessage, Boolean> admission) {
        this(agents, teams, queue, teamIdSupplier, rootRequestIdSupplier, admission, null);
    }

    AgentMessageRouter(AgentRegistry agents, TeamRegistry teams, AgentMessageQueue queue,
                       Supplier<String> teamIdSupplier, Supplier<String> rootRequestIdSupplier,
                       Function<AgentMessageQueue.QueuedMessage, Boolean> admission,
                       Supplier<Map<String, String>> inboundMetadataSupplier) {
        this.agents = agents;
        this.teams = teams;
        this.queue = queue;
        this.teamIdSupplier = teamIdSupplier;
        this.rootRequestIdSupplier = rootRequestIdSupplier;
        this.admission = admission;
        this.inboundMetadataSupplier = inboundMetadataSupplier;
    }

    AgentMessageQueue.EnqueueResult send(String senderId, String targetId, String content, int hopCount) {
        return send(senderId, targetId, content, hopCount, Map.of());
    }

    AgentMessageQueue.EnqueueResult send(String senderId, String targetId, String content, int hopCount,
                                         Map<String, String> extraMetadata) {
        return send(senderId, targetId, content, hopCount, extraMetadata, null, null);
    }

    /** Uses a stable message ID for persisted outbox retries. */
    AgentMessageQueue.EnqueueResult send(String senderId, String targetId, String content, int hopCount,
                                         Map<String, String> extraMetadata, String messageId) {
        return send(senderId, targetId, content, hopCount, extraMetadata, messageId, null);
    }

    /**
     * 显式团队事件入口：系统触发的控制事件（选举/评分）必须带权威 teamId，
     * 不能依赖调用线程是否恰好绑定了 currentTeamId。缺 teamId 直接拒绝入队。
     */
    AgentMessageQueue.EnqueueResult sendSystemEvent(String teamId, String targetId, String content,
                                                    Map<String, String> eventMetadata) {
        if (teamId == null || teamId.isBlank()) {
            logger.warn("Team event rejected", Map.of("reason", "MISSING_TEAM_CONTEXT",
                    "targetId", targetId == null ? "null" : targetId));
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        Map<String, String> metadata = new java.util.HashMap<>();
        if (eventMetadata != null) metadata.putAll(eventMetadata);
        metadata.put("teamId", teamId);
        // eventId 作为因果去重键：同一事件重投不会重复入队（VT-04）。
        String eventId = metadata.get("eventId");
        if (eventId != null && !eventId.isBlank()) metadata.put("dedupeKey", eventId);
        return send("system", targetId, content, 0, metadata, null, teamId);
    }

    private AgentMessageQueue.EnqueueResult send(String senderId, String targetId, String content, int hopCount,
                                                 Map<String, String> extraMetadata, String messageId,
                                                 String explicitTeamId) {
        if (targetId == null || content == null || content.isBlank() || hopCount >= MAX_HOP_COUNT) {
            return hopCount >= MAX_HOP_COUNT ? AgentMessageQueue.EnqueueResult.HOP_LIMIT
                    : AgentMessageQueue.EnqueueResult.INVALID;
        }
        if (!agents.exists(targetId)) {
            logger.warn("Target agent not found", Map.of("targetId", targetId));
            return AgentMessageQueue.EnqueueResult.INVALID;
        }
        AgentDefinition target = agents.get(targetId);
        if (target != null && !target.isConfigValid()) return AgentMessageQueue.EnqueueResult.INVALID;

        AgentMessageQueue.QueuedMessage message = new AgentMessageQueue.QueuedMessage(
                messageId == null || messageId.isBlank() ? UUID.randomUUID().toString().substring(0, 8) : messageId,
                senderId, content, hopCount);
        String teamId = (explicitTeamId != null && !explicitTeamId.isBlank())
                ? explicitTeamId
                : (teamIdSupplier == null ? null : teamIdSupplier.get());
        if (teamId != null) {
            TeamDefinition team = teams == null ? null : teams.get(teamId);
            if (teams != null && (team == null || !team.hasMember(targetId)
                    || (!isTrustedExternalSender(senderId) && !team.hasMember(senderId)))) {
                logger.warn("Rejected cross-team message route", Map.of("teamId", teamId,
                        "senderId", senderId == null ? "system" : senderId, "targetId", targetId));
                return AgentMessageQueue.EnqueueResult.INVALID;
            }
            message.getMetadata().put("teamId", teamId);
            String kind = "system".equals(senderId) ? "SYSTEM_REMINDER"
                    : ("user".equals(senderId) || "web".equals(senderId) || "main".equals(senderId)
                    ? "USER_TASK" : "AGENT_PRIVATE");
            message.getMetadata().put("messageKind", kind);
            String defaultEvent = "USER_TASK".equals(kind) ? "USER_REQUEST"
                    : ("SYSTEM_REMINDER".equals(kind) ? "CONTROL" : null);
            if (defaultEvent != null) message.getMetadata().put("eventType", defaultEvent);
            if ("USER_REQUEST".equals(defaultEvent)) message.getMetadata().put("requiresReply", "true");
            message.getMetadata().put("routingFingerprint",
                    Integer.toHexString(java.util.Objects.hash(senderId, targetId, content)));
            String rootRequestId = rootRequestIdSupplier == null ? null : rootRequestIdSupplier.get();
            message.getMetadata().put("rootRequestId", rootRequestId == null || rootRequestId.isBlank()
                    ? UUID.randomUUID().toString() : rootRequestId);
        }
        if (extraMetadata != null) message.getMetadata().putAll(extraMetadata);
        if (teamId != null && teams != null) {
            String eventType = message.getMetadata().get("eventType");
            if (eventType == null || !TEAM_EVENT_TYPES.contains(eventType)
                    || ("AGENT_PRIVATE".equals(message.getMetadata().get("messageKind"))
                    && !"TASK_DISPATCH".equals(eventType) && !"TASK_RESULT".equals(eventType)
                    && !"QUESTION".equals(eventType) && !"ANSWER".equals(eventType))) {
                logger.warn("Rejected team message without an allowed event contract", Map.of(
                        "teamId", teamId, "senderId", senderId == null ? "system" : senderId,
                        "eventType", eventType == null ? "none" : eventType));
                return AgentMessageQueue.EnqueueResult.INVALID;
            }
        }
        if (admission != null && !Boolean.TRUE.equals(admission.apply(message))) {
            logger.info("Team message rejected by run admission", Map.of(
                    "teamId", teamId == null ? "none" : teamId,
                    "targetId", targetId,
                    "from", senderId == null ? "system" : senderId));
            return AgentMessageQueue.EnqueueResult.ADMISSION_REJECTED;
        }
        // 成员互发/委派/重试完整继承发起人的请求级安全选择与身份（FR-06/FR-07）：
        // 否则队长派给成员 B 的子任务会丢失 FULL_AUTO，回退全局默认后重新弹窗。
        inheritSecurityMetadata(message.getMetadata());
        AgentMessageQueue.EnqueueResult result = queue.enqueue(targetId, message);
        if (result != AgentMessageQueue.EnqueueResult.ACCEPTED) return result;
        logger.info("Message sent to agent", Map.of(
                "from", senderId == null ? "system" : senderId,
                "to", targetId,
                "hops", hopCount,
                "queueSize", queue.getQueueSize(targetId)));
        return result;
    }

    private static boolean isTrustedExternalSender(String senderId) {
        return senderId == null || "system".equals(senderId) || "user".equals(senderId)
                || "web".equals(senderId) || "main".equals(senderId);
    }

    /** 把当前入站消息的请求级安全选择/身份继承到出站消息（不覆盖已有显式值）。 */
    private void inheritSecurityMetadata(Map<String, String> target) {
        Map<String, String> inbound = inboundMetadataSupplier == null ? null : inboundMetadataSupplier.get();
        if (inbound == null) return;
        copyKey(inbound, target, "securityApprovalMode");
        copyKey(inbound, target, "securityFileAccess");
        copyKey(inbound, target, "actorId");
        // 整棵执行树复用同一权威快照与执行根（TS-02）。
        copyKey(inbound, target, SecurityApprovalService.META_POLICY_VERSION);
        copyKey(inbound, target, SecurityApprovalService.META_NETWORK_ALLOWED);
        copyKey(inbound, target, SecurityApprovalService.META_PROCESS_ALLOWED);
        copyKey(inbound, target, SecurityApprovalService.META_SANDBOX_MODE);
        copyKey(inbound, target, SecurityApprovalService.META_ROOT_EXECUTION_ID);
    }

    private static void copyKey(Map<String, String> from, Map<String, String> to, String key) {
        String value = from.get(key);
        if (value != null && !value.isBlank()) to.putIfAbsent(key, value);
    }
}
