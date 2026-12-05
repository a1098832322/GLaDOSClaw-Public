package com.zl.ai.gladosclaw.cli;

/**
 * easter-egg 命令 —— GLaDOS 主题彩蛋（Still Alive 终端动画）。
 *
 * <p>本命令是彩蛋的<b>显式/演示入口</b>：{@code glados easter-egg}。真正的渲染逻辑
 * 已抽取到 {@link StillAlivePlayer}，供以下场景复用：</p>
 * <ul>
 *   <li>本命令（显式触发）；</li>
 *   <li>CLI Agent 对话中输入 {@code /bye glados}（隐藏触发）；</li>
 *   <li>Web 控制台连点版本号徽章（隐藏触发，经由 {@code /api/easter-egg/*}）。</li>
 * </ul>
 *
 * <p>歌词 <i>Still Alive</i> 版权归 Jonathan Coulton 与 Valve Software，仅作个人彩蛋
 * 展示；音频不随发行包分发，仅在检测到用户自行放置的 mp3 时调用系统播放器。</p>
 */
public final class EasterEggCommand extends CliCommand {

    @Override
    public String name() {
        return "easter-egg";
    }

    @Override
    public String description() {
        return "GLaDOS 主题彩蛋（Still Alive 终端动画）";
    }

    @Override
    public int execute(String[] args) throws Exception {
        boolean enableSound = true;
        boolean enableStay = true;
        for (String a : args) {
            if ("--no-sound".equals(a)) {
                enableSound = false;
            } else if ("--no-stay".equals(a)) {
                enableStay = false;
            } else {
                printUsage();
                return 1;
            }
        }

        if (!StillAlivePlayer.isAnsiTerminal()) {
            System.out.println(LOGO + " 当前终端不支持 ANSI 转义序列，彩蛋需要支持 ANSI 的终端（xterm / Windows Terminal / iTerm2 等）。");
            System.out.println("   提示：可尝试用 TERM=xterm 环境变量运行。");
            return 1;
        }

        return new StillAlivePlayer().play(enableSound, enableStay);
    }

    private void printUsage() {
        System.out.println(LOGO + " easter-egg - GLaDOS 主题彩蛋（Still Alive 终端动画）");
        System.out.println();
        System.out.println("用法: glados easter-egg [--no-sound] [--no-stay]");
        System.out.println("  --no-sound  关闭音频（仅显示歌词与 ASCII）");
        System.out.println("  --no-stay   播放结束后自动退出");
        System.out.println();
        System.out.println("音频：检测 ~/.glados/workspace/easter-egg/still-alive.mp3，存在则调用系统播放器；");
        System.out.println("      程序本身不内置、不下载任何受版权保护的音频文件。");
    }
}
