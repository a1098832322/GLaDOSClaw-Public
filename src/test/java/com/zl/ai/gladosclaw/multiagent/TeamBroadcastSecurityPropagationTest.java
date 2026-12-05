package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.agent.SecuritySelection;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 验证团队广播把权威发起人与请求级安全选择写入队列元数据，供成员执行继承。 */
@DisplayName("团队广播安全选择与身份透传")
class TeamBroadcastSecurityPropagationTest {

    @TempDir
    Path workspace;

    @Test
    @DisplayName("广播把 actorId 与 securitySelection 写入队列元数据")
    void broadcastWritesActorAndSecuritySelectionToMetadata() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("leader", "Leader", "lead").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-sec", "Security")
                .addMember("leader").leaderId("leader").build());

        AgentMessageQueue queue = new AgentMessageQueue();
        MultiAgentService service = new MultiAgentService(agents, teams, queue, null,
                new ToolRegistry(), new SessionManager(workspace.resolve("sessions").toString()),
                workspace.toString(), 4, 1024, false, null, null, null, false);

        SecuritySelection selection = new SecuritySelection(
                AgentSecurityConfig.ApprovalMode.AUTO, AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        service.broadcastToTeam("web", "team-sec", "处理这个任务", List.of(), true, null,
                "user:alice", selection);

        List<AgentMessageQueue.QueuedMessage> pending = queue.peekAll("leader");
        assertFalse(pending.isEmpty(), "队长应收到广播消息");
        AgentMessageQueue.QueuedMessage msg = pending.get(0);
        assertEquals("user:alice", msg.getMetadata().get("actorId"),
                "队列元数据应携带权威发起人");
        assertEquals("AUTO", msg.getMetadata().get("securityApprovalMode"),
                "队列元数据应携带审批模式");
        assertEquals("HOST_ACCESSIBLE", msg.getMetadata().get("securityFileAccess"),
                "队列元数据应携带目录范围");
    }

    @Test
    @DisplayName("不带安全选择时沿用环境默认（不写入覆盖字段）")
    void broadcastWithoutSelectionOmitsOverrideMetadata() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("leader", "Leader", "lead").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-sec2", "Security2")
                .addMember("leader").leaderId("leader").build());

        AgentMessageQueue queue = new AgentMessageQueue();
        MultiAgentService service = new MultiAgentService(agents, teams, queue, null,
                new ToolRegistry(), new SessionManager(workspace.resolve("sessions").toString()),
                workspace.toString(), 4, 1024, false, null, null, null, false);

        service.broadcastToTeam("web", "team-sec2", "处理这个任务", List.of(), true, null,
                "user:alice", null);

        List<AgentMessageQueue.QueuedMessage> pending = queue.peekAll("leader");
        assertFalse(pending.isEmpty(), "队长应收到广播消息");
        AgentMessageQueue.QueuedMessage msg = pending.get(0);
        assertEquals("user:alice", msg.getMetadata().get("actorId"));
        assertEquals(null, msg.getMetadata().get("securityApprovalMode"),
                "无安全选择时不应写入审批模式覆盖");
        assertEquals(null, msg.getMetadata().get("securityFileAccess"),
                "无安全选择时不应写入目录范围覆盖");
    }
}
