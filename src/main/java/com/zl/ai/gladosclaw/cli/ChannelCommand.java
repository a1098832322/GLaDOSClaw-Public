package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.ChannelsConfig;

import java.util.Map;

/** Lists channel configuration without requiring a running gateway. */
public class ChannelCommand extends CliCommand {
    @Override public String name() { return "channel"; }
    @Override public String description() { return "查看消息通道配置"; }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length != 1 || !"list".equalsIgnoreCase(args[0])) {
            printHelp();
            System.out.println("用法: glados channel list");
            return 1;
        }
        Config config = ConfigLoader.load(getConfigPath());
        for (Map.Entry<String, ChannelsConfig.ChannelState> entry : config.getChannels().getEntries().entrySet()) {
            ChannelsConfig.ChannelState state = entry.getValue();
            System.out.println(entry.getKey() + "\tenabled=" + state.isEnabled()
                    + "\tdmPolicy=" + state.getSettings().getOrDefault("dmPolicy", "pairing")
                    + "\tgroupPolicy=" + state.getSettings().getOrDefault("groupPolicy", "allowlist")
                    + "\tcontextVisibility=" + state.getSettings().getOrDefault("contextVisibility", "minimal"));
        }
        System.out.println("运行时 type/identity/health/lastError 请通过 GET /api/channels 查询（需 Gateway 在线）");
        return 0;
    }
}
