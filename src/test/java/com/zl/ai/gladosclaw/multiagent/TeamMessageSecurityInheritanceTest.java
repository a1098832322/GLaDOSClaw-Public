package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 验证成员互发/委派路由继承发起人的请求级安全选择与身份（FR-06/FR-07）。 */
@DisplayName("团队消息路由安全选择继承")
class TeamMessageSecurityInheritanceTest {

    @TempDir
    Path workspace;

    private AgentDefinition agent(String id, String name) {
        return AgentDefinition.builder(id, name, "role")
                .provider("openai").model("gpt-4o").build();
    }

    @Test
    @DisplayName("成员互发继承 securityApprovalMode/securityFileAccess/actorId")
    void routingInheritsSecurityMetadata() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(agent("leader", "Leader"));
        agents.create(agent("member", "Member"));
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-sec", "Security")
                .addMember("leader").addMember("member").leaderId("leader").build());

        AgentMessageQueue queue = new AgentMessageQueue();
        Map<String, String> inbound = Map.of(
                "securityApprovalMode", "FULL_AUTO",
                "securityFileAccess", "HOST_ACCESSIBLE",
                "actorId", "user:alice");
        AgentMessageRouter router = new AgentMessageRouter(agents, teams, queue,
                () -> "team-sec", () -> "root-1", msg -> true, () -> inbound);

        router.send("leader", "member", "do the task", 0, Map.of("eventType", "TASK_DISPATCH"));

        List<AgentMessageQueue.QueuedMessage> pending = queue.peekAll("member");
        assertFalse(pending.isEmpty(), "成员应收到委派消息");
        AgentMessageQueue.QueuedMessage msg = pending.get(0);
        assertEquals("FULL_AUTO", msg.getMetadata().get("securityApprovalMode"),
                "委派消息应继承审批模式 FULL_AUTO");
        assertEquals("HOST_ACCESSIBLE", msg.getMetadata().get("securityFileAccess"),
                "委派消息应继承目录范围");
        assertEquals("user:alice", msg.getMetadata().get("actorId"),
                "委派消息应继承发起人");
    }

    @Test
    @DisplayName("无入站安全选择时不注入，保持服务端默认")
    void routingWithoutInboundKeepsDefault() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(agent("leader", "Leader"));
        agents.create(agent("member", "Member"));
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-sec2", "Security2")
                .addMember("leader").addMember("member").leaderId("leader").build());

        AgentMessageQueue queue = new AgentMessageQueue();
        AgentMessageRouter router = new AgentMessageRouter(agents, teams, queue,
                () -> "team-sec2", () -> "root-1", msg -> true, () -> null);

        router.send("leader", "member", "do the task", 0, Map.of("eventType", "TASK_DISPATCH"));

        List<AgentMessageQueue.QueuedMessage> pending = queue.peekAll("member");
        assertFalse(pending.isEmpty(), "成员应收到委派消息");
        AgentMessageQueue.QueuedMessage msg = pending.get(0);
        assertNull(msg.getMetadata().get("securityApprovalMode"),
                "无入站安全选择时不应注入审批模式");
        assertNull(msg.getMetadata().get("actorId"),
                "无入站安全选择时不应注入发起人");
    }
}
