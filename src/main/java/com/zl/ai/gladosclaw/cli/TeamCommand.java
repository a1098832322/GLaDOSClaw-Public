package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.web.PasswordHashing;

import java.util.Map;

/** Manages the optional human-team identities in the local configuration. */
public class TeamCommand extends CliCommand {
    @Override public String name() { return "team"; }
    @Override public String description() { return "管理团队用户与角色"; }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length < 2 || !"user".equalsIgnoreCase(args[0])) {
            printHelp();
            System.out.println("用法: glados team user list");
            System.out.println("      glados team user add <username> <password> [--role guest]");
            System.out.println("      glados team user set-role <username> <role>");
            return 1;
        }
        Config config = ConfigLoader.load(getConfigPath());
        TeamConfig team = config.getTeam();
        switch (args[1].toLowerCase()) {
            case "list" -> {
                for (Map.Entry<String, TeamConfig.TeamUser> entry : team.getUsers().entrySet()) {
                    TeamConfig.TeamUser user = entry.getValue();
                    System.out.println(entry.getKey() + "\t" + user.getRole() + "\tenabled=" + user.isEnabled());
                }
            }
            case "add" -> {
                if (args.length < 4 || args[2].isBlank() || args[3].isBlank()) {
                    System.err.println("用法: glados team user add <username> <password> [--role guest]");
                    return 1;
                }
                if (team.getUsers().containsKey(args[2])) {
                    System.err.println("用户已存在");
                    return 1;
                }
                // 需求 §13.6 / 验收 §1 P0：仅大小写不同的用户名会在大小写不敏感的
                // 文件系统上折叠到同一个日记存储身份。建用户接口有这道检查，CLI 此前
                // 没有，因此 `team user add Alice` + `add alice` 能直接写出碰撞配置。
                if (collidesWithExistingUser(team, args[2])) {
                    System.err.println("用户名与已有用户碰撞（仅大小写不同会共用同一日记目录）："
                            + args[2] + "。请换一个用户名。");
                    return 1;
                }
                TeamConfig.TeamUser user = new TeamConfig.TeamUser();
                user.setDisplayName(args[2]);
                user.setRole(parseArgs(args, 4).getOrDefault("role", team.getDefaultRole()));
                user.setPasswordHash(PasswordHashing.hash(args[3]));
                team.getUsers().put(args[2], user);
                team.setEnabled(true);
                ConfigLoader.save(getConfigPath(), config);
                System.out.println("已添加团队用户: " + args[2]);
            }
            case "set-role" -> {
                if (args.length < 4) {
                    System.err.println("用法: glados team user set-role <username> <role>");
                    return 1;
                }
                TeamConfig.TeamUser user = team.getUsers().get(args[2]);
                if (user == null || !team.getRoles().containsKey(args[3])) {
                    System.err.println("用户或角色不存在");
                    return 1;
                }
                user.setRole(args[3]);
                ConfigLoader.save(getConfigPath(), config);
                System.out.println("已更新角色: " + args[2] + " -> " + args[3]);
            }
            default -> {
                System.err.println("未知用户操作: " + args[1]);
                return 1;
            }
        }
        return 0;
    }

    /**
     * 新用户名是否与已有用户碰撞（需求 §13.6 / 验收 §1 P0）。
     *
     * <p>复用与配置校验、建用户接口同一套 {@code ActorScopes} 判定，避免三处各写一份
     * 归一化逻辑而再次分叉。</p>
     */
    private static boolean collidesWithExistingUser(TeamConfig team, String candidate) {
        if (team == null || team.getUsers() == null || candidate == null) return false;
        java.util.List<String> names = new java.util.ArrayList<>(team.getUsers().keySet());
        names.add(candidate);
        return com.zl.ai.gladosclaw.util.ActorScopes.findEquivalents(names)
                .map(pair -> pair.contains(candidate))
                .orElse(false);
    }
}
