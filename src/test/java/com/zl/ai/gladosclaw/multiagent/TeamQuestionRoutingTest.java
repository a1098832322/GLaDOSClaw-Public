package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 团队模式问询路由测试。
 *
 * <p>验证：团队成员（会话键 {@code agent:<id>}）调用 ask_user 提问时，问询被路由到
 * 发起这轮团队任务的人，而不是留在成员自己的会话里无人应答。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=TeamQuestionRoutingTest</pre>
 */
@DisplayName("团队模式问询路由测试")
class TeamQuestionRoutingTest {

    @TempDir
    Path workspace;

    private MultiAgentService buildService(AgentRegistry agents, TeamRegistry teams, UserQuestionService uqs) {
        MultiAgentService service = new MultiAgentService(
                agents, teams, new AgentMessageQueue(), null,
                new ToolRegistry(), new SessionManager(workspace.resolve("sessions").toString()),
                workspace.toString(), 4, 1024, false, null, null, null, false);
        service.setUserQuestionService(uqs);
        return service;
    }

    /** 发起一次问询并捕获它的路由信息（用超时兜底，避免测试长期阻塞）。 */
    private static UserQuestionService.PendingQuestion captureRouting(UserQuestionService uqs,
                                                                      String sessionKey,
                                                                      String teamId) throws Exception {
        AtomicReference<UserQuestionService.PendingQuestion> seen = new AtomicReference<>();
        uqs.setOnPending(seen::getAndSet);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<List<UserQuestionService.Answer>> ignored = pool.submit(() -> uqs.ask(
                    sessionKey, null, teamId, "Worker",
                    List.of(new UserQuestionService.Question("标签", "怎么选？", false, List.of(
                            new UserQuestionService.Option("A", ""),
                            new UserQuestionService.Option("B", "")))), null));
            long deadline = System.currentTimeMillis() + 5_000L;
            while (seen.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertNotNull(seen.get(), "应捕获到待作答问询");
            ignored.get(5, TimeUnit.SECONDS);
            return seen.get();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("团队成员提问：路由到本轮团队任务的发起人")
    void teamMemberQuestion_routesToInitiator() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("worker", "Worker", "work").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-flow", "Flow").addMember("worker").leaderId("worker").build());

        UserQuestionService uqs = new UserQuestionService();
        uqs.setTimeoutMillis(80L);
        MultiAgentService service = buildService(agents, teams, uqs);

        // 人类从 web 发起这轮团队任务
        service.broadcastToTeam("web", "team-flow", "please implement the change");

        UserQuestionService.PendingQuestion pending = captureRouting(uqs, "agent:worker", "team-flow");

        assertEquals("agent:worker", pending.sessionKey, "发起会话应保持成员会话");
        assertEquals("web", pending.originSessionKey, "作答人应是团队任务的发起人");
        assertTrue(pending.isDelegated(), "发起会话与作答人不同，应标记为委派问询");
    }

    @Test
    @DisplayName("未记录发起人时退回成员自身会话，问询不会被丢掉")
    void unknownInitiator_fallsBackToMemberSession() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        agents.create(AgentDefinition.builder("worker", "Worker", "work").build());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        teams.create(TeamDefinition.builder("team-flow", "Flow").addMember("worker").leaderId("worker").build());

        UserQuestionService uqs = new UserQuestionService();
        uqs.setTimeoutMillis(80L);
        buildService(agents, teams, uqs);
        // 故意不广播：没有发起人可路由

        UserQuestionService.PendingQuestion pending = captureRouting(uqs, "agent:worker", "team-flow");

        assertEquals("agent:worker", pending.originSessionKey, "查不到发起人时退回自身，不能丢问询");
        assertFalse(pending.isDelegated());
    }

    @Test
    @DisplayName("非团队会话：解析器不干预（主对话自问自答）")
    void nonAgentSession_isUntouched() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        UserQuestionService uqs = new UserQuestionService();
        uqs.setTimeoutMillis(80L);
        buildService(agents, teams, uqs);

        UserQuestionService.PendingQuestion pending = captureRouting(uqs, "web:chat-1", "");

        assertEquals("web:chat-1", pending.originSessionKey);
        assertFalse(pending.isDelegated());
    }
}
