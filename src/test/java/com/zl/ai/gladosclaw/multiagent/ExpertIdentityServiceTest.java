package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 专家身份解析与绑定测试（需求 §17.1 ExpertIdentityResolverTest / ExpertSessionBindingTest）。
 */
@DisplayName("专家身份解析与绑定测试")
class ExpertIdentityServiceTest {

    @TempDir
    Path tempDir;

    private AgentRegistry registryWith(AgentDefinition... agents) throws IOException {
        AgentRegistry registry = new AgentRegistry(tempDir.resolve("agents-" + System.nanoTime()).toString());
        for (AgentDefinition agent : agents) {
            registry.create(agent);
        }
        return registry;
    }

    private static AgentDefinition expert(String id, String name, String prompt, String status) {
        AgentDefinition agent = AgentDefinition.builder(id, name, prompt)
                .description("测试专家")
                .model("test-model")
                .provider("test-provider")
                .status(status)
                .allowedTools(List.of("read_file", "search_code"))
                .build();
        return agent;
    }

    private ExpertIdentityService service(AgentRegistry registry, SessionManager sessions) {
        Config config = new Config();
        ExpertIdentityService service = new ExpertIdentityService(sessions, config);
        service.setAgentRegistry(registry);
        return service;
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("有效专家解析成功并携带配置版本与工具白名单")
    void resolvesValidExpert() throws IOException {
        AgentDefinition agent = expert("sec", "安全专家", "你是安全专家。", "idle");
        AgentRegistry registry = registryWith(agent);
        ExpertIdentityService service = service(registry, new SessionManager(tempDir.toString()));

        var resolution = service.resolve("sec", "owner");
        assertTrue(resolution.available());
        assertEquals("安全专家", resolution.view().name());
        assertEquals("你是安全专家。", resolution.view().systemPrompt());
        assertEquals(String.valueOf(agent.getUpdatedAt()), resolution.view().configVersion());
        assertEquals(List.of("read_file", "search_code"), resolution.view().allowedTools());
        assertTrue(resolution.view().hasToolRestrictions());
    }

    @Test
    @DisplayName("专家不存在、停用、无 Prompt 分别给出明确失效原因")
    void reportsUnavailabilityReasons() throws IOException {
        AgentRegistry registry = registryWith(
                expert("gone", "消失专家", "prompt", "idle"),
                expert("stopped", "停用专家", "prompt", "offline"),
                expert("noprompt", "无Prompt专家", "", "idle"));
        registry.delete("gone");
        ExpertIdentityService service = service(registry, new SessionManager(tempDir.toString()));

        assertEquals(ExpertIdentityService.Unavailability.NOT_FOUND,
                service.resolve("gone", "owner").unavailability());
        assertEquals(ExpertIdentityService.Unavailability.DISABLED,
                service.resolve("stopped", "owner").unavailability());
        assertEquals(ExpertIdentityService.Unavailability.NO_PROMPT,
                service.resolve("noprompt", "owner").unavailability());
    }

    @Test
    @DisplayName("角色 agents 范围外的专家对受限用户不可绑定")
    void enforcesAgentScope() throws IOException {
        AgentRegistry registry = registryWith(expert("sec", "安全专家", "prompt", "idle"));
        Config config = new Config();
        // 启用团队模式（isAuthEnabled 随之生效），给用户 alice 配置受限 agents 范围
        com.zl.ai.gladosclaw.config.TeamConfig team = config.getTeam();
        team.setEnabled(true);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamUser alice = new com.zl.ai.gladosclaw.config.TeamConfig.TeamUser();
        alice.setRole("restricted");
        alice.setEnabled(true);
        team.getUsers().put("alice", alice);
        com.zl.ai.gladosclaw.config.TeamConfig.TeamRole role = new com.zl.ai.gladosclaw.config.TeamConfig.TeamRole();
        role.setAgents(List.of("other-expert"));
        team.getRoles().put("restricted", role);

        ExpertIdentityService service = new ExpertIdentityService(
                new SessionManager(tempDir.toString()), config);
        service.setAgentRegistry(registry);

        assertEquals(ExpertIdentityService.Unavailability.NO_ACCESS,
                service.resolve("sec", "alice").unavailability());
    }

    // ------------------------------------------------------------------
    // 会话绑定
    // ------------------------------------------------------------------

    @Test
    @DisplayName("绑定后 metadata 写入专家 ID/快照/版本并归入专家团分组")
    void bindWritesMetadata() throws IOException {
        AgentRegistry registry = registryWith(expert("sec", "安全专家", "prompt", "idle"));
        SessionManager sessions = new SessionManager(tempDir.toString());
        ExpertIdentityService service = service(registry, sessions);
        sessions.getOrCreate("web:1727251200000");

        var result = service.bindExpert("web:1727251200000", "sec", "owner", "expert_card");
        assertTrue(result.success());
        assertEquals("安全专家", result.expertName());
        assertEquals(SessionMetadata.GROUP_EXPERT_TEAM, result.conversationGroup());

        SessionMetadata metadata = sessions.getOrCreate("web:1727251200000").getMetadata();
        assertEquals("sec", metadata.getExpertId());
        assertEquals("安全专家", metadata.getExpertNameSnapshot());
        assertEquals("expert_card", metadata.getCreatedFrom());
        assertTrue(metadata.hasExpertIdentity());
    }

    @Test
    @DisplayName("解除绑定后回到普通分组且专家字段清空")
    void unbindClearsMetadata() throws IOException {
        AgentRegistry registry = registryWith(expert("sec", "安全专家", "prompt", "idle"));
        SessionManager sessions = new SessionManager(tempDir.toString());
        ExpertIdentityService service = service(registry, sessions);
        service.bindExpert("web:1", "sec", "owner", "role_selector");

        var result = service.unbindExpert("web:1", "owner");
        assertTrue(result.success());
        assertEquals(SessionMetadata.GROUP_NORMAL, result.conversationGroup());

        SessionMetadata metadata = sessions.getOrCreate("web:1").getMetadata();
        assertFalse(metadata.hasExpertIdentity());
        assertNull(metadata.getExpertNameSnapshot());
    }

    @Test
    @DisplayName("BOT 通道会话拒绝绑定专家（§7.2 修订）")
    void botSessionRejectsBinding() throws IOException {
        AgentRegistry registry = registryWith(expert("sec", "安全专家", "prompt", "idle"));
        SessionManager sessions = new SessionManager(tempDir.toString());
        ExpertIdentityService service = service(registry, sessions);

        var result = service.bindExpert("bot:qq:123", "sec", "owner", "role_selector");
        assertFalse(result.success());
        assertEquals("仅 Web 主对话会话可绑定专家身份", result.error());
        // 未落任何专家元数据（会话此前不存在，metadata 仍为空）
        SessionMetadata metadata = sessions.getOrCreate("bot:qq:123").getMetadata();
        assertTrue(metadata == null || !metadata.hasExpertIdentity());
    }

    @Test
    @DisplayName("BOT 通道会话即使残留 expertId 也解析为未绑定（§7.2 修订）")
    void botSessionResolvesToNoBinding() throws IOException {
        AgentRegistry registry = registryWith(expert("sec", "安全专家", "prompt", "idle"));
        SessionManager sessions = new SessionManager(tempDir.toString());
        ExpertIdentityService service = service(registry, sessions);

        // 模拟历史遗留绑定：直接写元数据（绕过 bindExpert 的通道校验）
        Session session = sessions.getOrCreate("bot:qq:123");
        SessionMetadata metadata = session.metadata();
        metadata.setExpertId("sec");
        metadata.setExpertNameSnapshot("安全专家");
        sessions.save(session);

        var resolution = service.resolveForSession("bot:qq:123", "owner");
        assertFalse(resolution.available());
        assertFalse(resolution.unavailable());
        assertNull(resolution.viewOrNull());
        assertFalse(service.supportsExpertIdentity("bot:qq:123"));
        assertTrue(service.supportsExpertIdentity("web:1"));
    }

    @Test
    @DisplayName("失效专家绑定被拒绝且带原因")
    void bindRejectsUnavailableExpert() throws IOException {
        AgentRegistry registry = registryWith(expert("stopped", "停用专家", "prompt", "offline"));
        SessionManager sessions = new SessionManager(tempDir.toString());
        ExpertIdentityService service = service(registry, sessions);

        var result = service.bindExpert("web:2", "stopped", "owner", "role_selector");
        assertFalse(result.success());
        assertEquals(ExpertIdentityService.Unavailability.DISABLED.label(), result.error());
    }

    @Test
    @DisplayName("会话未绑定时解析返回 NO_BINDING，不注入专家身份")
    void unboundSessionResolvesToNoBinding() throws IOException {
        SessionManager sessions = new SessionManager(tempDir.toString());
        sessions.getOrCreate("web:3").addMessage("user", "普通对话");
        ExpertIdentityService service = service(registryWith(expert("sec", "安全专家", "p", "idle")), sessions);

        var resolution = service.resolveForSession("web:3", "owner");
        assertFalse(resolution.available());
        assertFalse(resolution.unavailable());
        assertNull(resolution.viewOrNull());
    }
}
