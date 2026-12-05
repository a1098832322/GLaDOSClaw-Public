package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 锁定投票与互评故障修复的关键回归：选举通知带 teamId、评分回合目标持久化、@ 前缀规范化。 */
@DisplayName("团队投票与互评故障修复")
class TeamVotingRatingFixTest {

    @TempDir
    Path workspace;

    private AgentRegistry agents;
    private TeamRegistry teams;
    private AgentMessageQueue queue;

    private void setUpTeam() throws Exception {
        agents = new AgentRegistry(workspace.toString());
        teams = new TeamRegistry(workspace.toString(), agents);
        List<String> ids = List.of("leader", "architect", "tester");
        for (String id : ids) {
            agents.create(AgentDefinition.builder(id, id, "test")
                    .provider("openai").model("gpt-4o").build());
        }
        teams.create(TeamDefinition.builder("team-sec", "Security")
                .leaderId("leader").memberIds(ids).build());
        queue = new AgentMessageQueue();
    }

    private MultiAgentService service() {
        return new MultiAgentService(agents, teams, queue, null,
                new com.zl.ai.gladosclaw.tools.ToolRegistry(),
                new SessionManager(workspace.resolve("sessions").toString()),
                workspace.toString(), 10, 1024, false, null, null, null, false);
    }

    @Test
    @DisplayName("选举通知带权威 teamId 与 LEADER_ELECTION 事件类型")
    void electionNoticeCarriesTeamContext() throws Exception {
        setUpTeam();
        MultiAgentService service = service();
        Method trigger = MultiAgentService.class.getDeclaredMethod("triggerCaptainElection", String.class);
        trigger.setAccessible(true);
        trigger.invoke(service, "team-sec");

        for (String target : List.of("architect", "tester")) {
            List<AgentMessageQueue.QueuedMessage> pending = queue.peekAll(target);
            assertFalse(pending.isEmpty(), "非队长成员应收到选举通知：" + target);
            AgentMessageQueue.QueuedMessage msg = pending.get(0);
            assertEquals("team-sec", msg.getMetadata().get("teamId"),
                    "选举通知必须携带权威 teamId");
            assertEquals("LEADER_ELECTION", msg.getMetadata().get("eventType"),
                    "选举通知事件类型应为 LEADER_ELECTION");
            assertEquals("true", msg.getMetadata().get("requiresReply"),
                    "选举通知应要求回复");
        }
    }

    @Test
    @DisplayName("评分回合持久化被评目标与评分资格集合")
    void scoreRoundPersistsTargetAndEligibleRaters() throws Exception {
        TeamScoreRound round = new TeamScoreRound();
        round.roundId = "r1";
        round.teamId = "team-sec";
        round.generation = 1;
        round.participantIds = new java.util.ArrayList<>(List.of("leader", "architect", "tester"));
        round.targetParticipantIds = new java.util.ArrayList<>(List.of("leader", "architect", "tester"));
        round.eligibleRaterIds = new java.util.ArrayList<>(List.of("leader", "architect", "tester"));
        round.settlementReason = "COVERAGE";
        round.settlementVersion = 1;
        round.normalizeParticipants();

        assertEquals(List.of("leader", "architect", "tester"), round.effectiveTargets(),
                "被评目标默认等于参与者（含队长）");
        assertEquals(1, round.settlementVersion);
        assertEquals("COVERAGE", round.settlementReason);
    }

    @Test
    @DisplayName("旧回合无 targetParticipantIds 时回退到 participantIds")
    void legacyRoundFallsBackToParticipants() {
        TeamScoreRound round = new TeamScoreRound();
        round.roundId = "r1";
        round.participantIds = new java.util.ArrayList<>(List.of("a", "b"));
        round.normalizeParticipants();
        assertEquals(List.of("a", "b"), round.effectiveTargets(),
                "旧回合缺 targetParticipantIds 应回退 participantIds");
    }

    @Test
    @DisplayName("@ 前缀候选 ID 规范化后提交成功")
    void atPrefixCandidateIsNormalized() {
        assertEquals("agent-a", MultiAgentService.stripAtPrefix("@agent-a"));
        assertEquals("agent-a", MultiAgentService.stripAtPrefix("agent-a"));
        assertEquals(null, MultiAgentService.stripAtPrefix(null));
    }

    @Test
    @DisplayName("AgentRating 区分缺失评分与真实评分")
    void ratingDistinguishesMissingFromPresent() {
        AgentRating ratings = new AgentRating();
        ratings.addEntry("from-a", "A", "to-x", 0.0, "", "互评", "r1");
        assertTrue(ratings.hasRatingFor("to-x", "r1"), "有评分应识别为 RATED");
        assertFalse(ratings.hasRatingFor("to-y", "r1"), "无评分应识别为缺失");
        assertEquals(0.0, ratings.getAverageFor("to-x", "r1"), "真实 0 分应保留");
    }
}
