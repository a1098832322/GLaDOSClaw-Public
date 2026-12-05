package com.zl.ai.gladosclaw.multiagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** VT-01/VT-02：旧选举/评分通知的回合与代际绑定 + 评分资格校验（纯函数）。 */
@DisplayName("投票评分回合绑定与资格校验")
class TeamRoundBindingValidationTest {

    private TeamElectionState election(String electionId, String scoreRoundId, long generation) {
        TeamElectionState e = new TeamElectionState();
        e.electionId = electionId;
        e.scoreRoundId = scoreRoundId;
        e.generation = generation;
        return e;
    }

    private TeamScoreRound round(String roundId, long generation, List<String> participants, List<String> eligible) {
        TeamScoreRound r = new TeamScoreRound();
        r.roundId = roundId;
        r.generation = generation;
        r.participantIds = new java.util.ArrayList<>(participants);
        r.eligibleRaterIds = eligible == null ? null : new java.util.ArrayList<>(eligible);
        return r;
    }

    @Test
    @DisplayName("投票必须绑定到当前选举，旧 electionId/scoreRoundId/generation 一律拒绝")
    void voteRejectsStaleElectionContext() {
        TeamElectionState current = election("e2", "r2", 5);
        assertNull(MultiAgentService.validateElectionBinding(
                Map.of("electionId", "e2", "scoreRoundId", "r2", "generation", "5"), current));

        assertEquals("VOTE_CONTEXT_MISSING",
                code(MultiAgentService.validateElectionBinding(Map.of(), current)));
        assertEquals("ELECTION_STALE",
                code(MultiAgentService.validateElectionBinding(
                        Map.of("electionId", "e1"), current)));
        assertEquals("ROUND_STALE",
                code(MultiAgentService.validateElectionBinding(
                        Map.of("electionId", "e2", "scoreRoundId", "r1"), current)));
        assertEquals("GENERATION_STALE",
                code(MultiAgentService.validateElectionBinding(
                        Map.of("electionId", "e2", "scoreRoundId", "r2", "generation", "4"), current)));
    }

    @Test
    @DisplayName("评分必须绑定到当前开放回合，旧 roundId/generation 拒绝")
    void ratingRejectsStaleRoundContext() {
        TeamScoreRound current = round("r2", 5, List.of("a", "b"), List.of("a", "b"));
        assertNull(MultiAgentService.validateScoreRoundBinding(
                Map.of("scoreRoundId", "r2", "generation", "5"), current));

        assertEquals("ROUND_CONTEXT_MISSING",
                code(MultiAgentService.validateScoreRoundBinding(Map.of(), current)));
        assertEquals("ROUND_STALE",
                code(MultiAgentService.validateScoreRoundBinding(
                        Map.of("scoreRoundId", "r1"), current)));
        assertEquals("GENERATION_STALE",
                code(MultiAgentService.validateScoreRoundBinding(
                        Map.of("scoreRoundId", "r2", "generation", "4"), current)));
    }

    @Test
    @DisplayName("评分资格只按 eligibleRaterIds 判定，旧回合缺该集合回退 participantIds")
    void raterEligibilityUsesEligibleRaterIdsWithFallback() {
        TeamScoreRound restricted = round("r2", 5, List.of("leader", "member-a", "member-b"), List.of("leader"));
        assertNull(MultiAgentService.validateRaterEligibility(restricted, "leader"));
        assertEquals("RATER_NOT_ELIGIBLE",
                code(MultiAgentService.validateRaterEligibility(restricted, "member-a")));

        TeamScoreRound legacy = round("r1", 1, List.of("leader", "member-a", "member-b"), null);
        assertEquals(List.of("leader", "member-a", "member-b"), legacy.effectiveRaterIds(),
                "旧回合 eligibleRaterIds 空时回退 participantIds");
        assertNull(MultiAgentService.validateRaterEligibility(legacy, "member-a"));
    }

    private static String code(String message) {
        // 错误消息形如「...（CODE）。」，提取括号内的错误码便于断言。
        int open = message.indexOf('（');
        int close = message.indexOf('）');
        return open >= 0 && close > open ? message.substring(open + 1, close) : message;
    }
}
