package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.TeamConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收 §1 P0：{@code glados team user add} 必须与建用户接口用同一套身份碰撞判定。
 *
 * <p>回归背景：碰撞检查此前只加在 HTTP 建用户接口上，CLI 路径只查"用户名是否已存在"。
 * 于是 {@code team user add Alice} 之后再 {@code add alice} 能直接写出碰撞配置，
 * 而配置校验当时又没有生产调用方，两个身份就会静默折叠到同一个日记目录。</p>
 */
@DisplayName("CLI 建用户的大小写身份碰撞闸门")
class TeamCommandIdentityCollisionTest {

    @TempDir
    Path workspace;

    /** 测试用配置文件的显式路径：不依赖 user.home，也不碰默认配置路径。 */
    private Path configFile;

    /**
     * 在临时目录里准备一份启用了团队、含指定用户的配置，并返回指向它的命令。
     *
     * <p>用 {@code setConfigPath} 显式指定路径，而不是依赖改写 {@code user.home}：
     * 这样即使 home 沙箱再次失效，也不可能写到开发者真实配置。</p>
     */
    private TeamCommand commandWith(String... usernames) throws Exception {
        configFile = workspace.resolve("team-config.json");
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        TeamConfig team = config.getTeam();
        team.setEnabled(true);
        for (String name : usernames) {
            TeamConfig.TeamUser user = new TeamConfig.TeamUser();
            user.setRole("guest");
            user.setEnabled(true);
            team.getUsers().put(name, user);
        }
        ConfigLoader.save(configFile.toString(), config);

        TeamCommand command = new TeamCommand();
        command.setConfigPath(configFile.toString());
        return command;
    }

    private TeamConfig loadTeam() throws Exception {
        return ConfigLoader.load(configFile.toString()).getTeam();
    }

    @Test
    @DisplayName("大小写变体用户名被拒绝，且不写入配置")
    void caseVariantUsernameIsRejectedByCli() throws Exception {
        TeamCommand command = commandWith("Alice");

        int exit = command.execute(new String[] {"user", "add", "alice", "password123"});

        assertEquals(1, exit, "碰撞用户名必须让命令失败");
        TeamConfig team = loadTeam();
        assertFalse(team.getUsers().containsKey("alice"), "碰撞用户名不得写入配置");
        assertTrue(team.getUsers().containsKey("Alice"), "已有用户不应被改动");
    }

    @Test
    @DisplayName("完全不同名的用户照常可以添加")
    void distinctUsernameIsAcceptedByCli() throws Exception {
        TeamCommand command = commandWith("Alice");

        int exit = command.execute(new String[] {"user", "add", "bob", "password123"});

        assertEquals(0, exit, "不同用户名不应被闸门挡住");
        TeamConfig team = loadTeam();
        assertTrue(team.getUsers().containsKey("bob"), "正常用户必须写入配置");
        assertNotNull(team.getUser("bob"));
        assertNotNull(team.getUser("bob").getPasswordHash(), "密码应被哈希后保存");
    }

    @Test
    @DisplayName("已有同名用户仍按原语义拒绝")
    void exactDuplicateStillRejected() throws Exception {
        TeamCommand command = commandWith("alice");

        int exit = command.execute(new String[] {"user", "add", "alice", "password123"});

        assertEquals(1, exit);
        assertNotNull(loadTeam().getUser("alice"));
    }

    @Test
    @DisplayName("首个用户可正常创建（不因空名单误判碰撞）")
    void firstUserCanBeCreated() throws Exception {
        TeamCommand command = commandWith();

        int exit = command.execute(new String[] {"user", "add", "alice", "password123"});

        assertEquals(0, exit);
        assertNotNull(loadTeam().getUser("alice"));
    }

    @Test
    @DisplayName("碰撞判定复用同一套等价规则：无关用户名不误报")
    void unrelatedUsernamesAreNotTreatedAsEquivalent() {
        assertTrue(com.zl.ai.gladosclaw.util.ActorScopes
                        .findEquivalents(java.util.List.of("alice", "bob")).isEmpty(),
                "无关用户名不应被判为等价");
        assertTrue(com.zl.ai.gladosclaw.util.ActorScopes
                        .findEquivalents(java.util.List.of("Alice", "alice")).isPresent(),
                "大小写变体必须被判为等价");
    }
}
