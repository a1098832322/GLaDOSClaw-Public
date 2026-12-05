package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.channels.PairingStore;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Manages channel DM pairing approvals outside the running gateway. */
public class PairingCommand extends CliCommand {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_LOCAL_DATE_TIME
            .withZone(ZoneId.systemDefault());

    @Override public String name() { return "pairing"; }
    @Override public String description() { return "管理消息通道配对"; }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length < 1) {
            printHelp();
            System.out.println("用法: glados pairing approve <channel> <code> [--by operator]");
            System.out.println("      glados pairing revoke <channel> <userId>");
            System.out.println("      glados pairing list [channel]");
            return 1;
        }
        Config config = ConfigLoader.load(getConfigPath());
        PairingStore store = new PairingStore(config.getWorkspacePath());
        return switch (args[0].toLowerCase()) {
            case "approve" -> approve(store, args);
            case "revoke" -> revoke(store, args);
            case "list" -> list(store, args);
            default -> {
                printHelp();
                yield 1;
            }
        };
    }

    private int approve(PairingStore store, String[] args) {
        if (args.length < 3) {
            System.err.println("用法: glados pairing approve <channel> <code> [--by operator]");
            return 1;
        }
        String approvedBy = parseArgs(args, 3).getOrDefault("by", "operator");
        PairingStore.ApprovalResult result = store.approve(args[1], args[2], approvedBy);
        if (!result.approved()) {
            System.err.println("配对批准失败: " + result.reason());
            return 1;
        }
        System.out.println("已批准配对: channel=" + args[1] + ", userId=" + result.channelUserId());
        return 0;
    }

    private int revoke(PairingStore store, String[] args) {
        if (args.length < 3) {
            System.err.println("用法: glados pairing revoke <channel> <userId>");
            return 1;
        }
        if (!store.revoke(args[1], args[2])) {
            System.err.println("未找到已批准的配对");
            return 1;
        }
        System.out.println("已撤销配对: channel=" + args[1] + ", userId=" + args[2]);
        return 0;
    }

    private int list(PairingStore store, String[] args) {
        String channel = args.length >= 2 ? args[1] : null;
        var records = store.list(channel);
        if (records.isEmpty()) {
            System.out.println("没有配对记录");
            return 0;
        }
        for (PairingStore.PairingRecord record : records) {
            System.out.println(record.channel + "\t" + record.channelUserId + "\t"
                    + record.status + "\tcreated=" + format(record.createdAt)
                    + "\texpires=" + format(record.expiresAt));
        }
        return 0;
    }

    private static String format(java.time.Instant value) {
        return value == null ? "-" : TIME.format(value);
    }
}
