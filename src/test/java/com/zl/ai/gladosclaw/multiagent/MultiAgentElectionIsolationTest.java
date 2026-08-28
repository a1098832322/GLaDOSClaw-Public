package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiAgentElectionIsolationTest {

    @TempDir
    Path workspace;

    @Test
    void rejectingOneTeamElectionDoesNotClearAnotherTeam() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        createTeam(agents, teams, "team-alpha", "alpha");
        createTeam(agents, teams, "team-beta", "beta");

        MultiAgentService service = new MultiAgentService(agents, teams, new AgentMessageQueue(), null, null,
                new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                10, 1024, false, null, null, null, false);
        Method trigger = MultiAgentService.class.getDeclaredMethod("triggerCaptainElection", String.class);
        trigger.setAccessible(true);
        trigger.invoke(service, "team-alpha");
        trigger.invoke(service, "team-beta");

        assertTrue(service.isElectionInProgress("team-alpha"));
        assertTrue(service.isElectionInProgress("team-beta"));

        service.rejectElection("team-alpha");

        assertFalse(service.isElectionInProgress("team-alpha"));
        assertTrue(service.isElectionInProgress("team-beta"));
    }

    @Test
    void electionSurvivesServiceRestart() throws Exception {
        AgentRegistry agents = new AgentRegistry(workspace.toString());
        TeamRegistry teams = new TeamRegistry(workspace.toString(), agents);
        createTeam(agents, teams, "team-restart", "restart");

        MultiAgentService first = new MultiAgentService(agents, teams, new AgentMessageQueue(), null, null,
                new SessionManager(workspace.resolve("sessions").toString()), workspace.toString(),
                10, 1024, false, null, null, null, false);
        Method trigger = MultiAgentService.class.getDeclaredMethod("triggerCaptainElection", String.class);
        trigger.setAccessible(true);
        trigger.invoke(first, "team-restart");

        MultiAgentService second = new MultiAgentService(agents, teams, new AgentMessageQueue(), null, null,
                new SessionManager(workspace.resolve("sessions-2").toString()), workspace.toString(),
                10, 1024, false, null, null, null, false);
        second.start();
        try {
            assertTrue(second.isElectionInProgress("team-restart"));
        } finally {
            second.stop();
        }
    }

    private void createTeam(AgentRegistry agents, TeamRegistry teams, String teamId, String prefix) throws Exception {
        List<String> ids = List.of(prefix + "-leader", prefix + "-one", prefix + "-two");
        for (String id : ids) {
            agents.create(AgentDefinition.builder(id, id, "test")
                    .provider("provider").model("model").build());
        }
        teams.create(TeamDefinition.builder(teamId, teamId)
                .leaderId(ids.get(0)).memberIds(ids).build());
    }
}
