package com.zl.ai.gladosclaw.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;

/**
 * Still Alive 彩蛋的渲染与数据服务 —— 时间轴数据驱动 + 终端渲染。
 *
 * <p>把整段动画编排成一张歌词/动作时间表，主循环只负责毫秒级轮询"到点触发"。
 * 到点后按事件类型分发动作：换行歌词、续写歌词、切 ASCII 帧、清歌词、启动 credits、
 * 结束。时间轴统一采用<b>相对音频起播的整数毫秒</b>（{@link #CLOCK_BASIS}），任何客户端
 * 都不得再按歌曲总时长隐式缩放事件时间。</p>
 *
 * <p>本类同时是 CLI 彩蛋与 Web 彩蛋的<b>单一数据源</b>：</p>
 * <ul>
 *   <li>CLI 端：{@link #play(boolean, boolean)} 在终端渲染动画；</li>
 *   <li>Web 端：{@link #frames()} 暴露十帧元数据、{@link #timeline()} 暴露歌词时间轴，
 *       由 {@code /api/easter-egg/data} 下发；{@link #findAudioIn(Path)} 暴露受控目录内
 *       的本地音频，由 {@code /api/easter-egg/audio} 流式返回。</li>
 * </ul>
 *
 * <p>设计与版权边界：</p>
 * <ul>
 *   <li>歌词 <i>Still Alive</i> 版权归 Jonathan Coulton 与 Valve Software，仅作个人彩蛋
 *       展示，不随发行包分发音频文件；</li>
 *   <li>ASCII art 为主题自绘（参考 Portal / Aperture 的视觉语言，不复制任何第三方
 *       项目的图案与代码）；</li>
 *   <li>音频仅在检测到用户自行放置的 mp3 文件时才调用系统播放器，程序本身不内置、
 *       不下载、不分发任何受版权保护的音频内容。</li>
 * </ul>
 */
public final class StillAlivePlayer {

    /** 数据 schema 版本；客户端据此判断字段契约是否匹配。 */
    public static final int SCHEMA_VERSION = 1;
    /** 时间基准声明：所有 {@code timeMs} 均为相对音频起播点的毫秒数。 */
    public static final String CLOCK_BASIS = "audio-relative-ms";
    /** 轨道档案：时间戳以本地参考音频（约 176.4s 的 Still Alive mp3）为准校准。 */
    public static final String TRACK_PROFILE = "still-alive-reference-176.4s";

    /** 逻辑字符栅格：40 列 × 20 行（字符单元宽 {@code cw}、行步进 {@code 2×cw}）。 */
    public static final int ASCII_COLS = 40;
    public static final int ASCII_ROWS = 20;
    /** 原始时间轴中音乐起播点（百分之一秒）：710 = 7.10 秒。 */
    private static final int MUSIC_START_CENTISECONDS = 710;

    /**
     * 时间轴事件类型（显式语义，替代含义模糊的 {@code mode} 数字）。
     *
     * <p>{@code CLEAR_LYRICS} 只清歌词，绝不清空当前 ASCII 帧；结束画面因此保留最后一帧。
     * 历史上 {@code mode=3} 曾同时清空歌词与图案，会抹掉结束画面。</p>
     */
    public enum CueType {
        /** 换行歌词（新起一行）。 */
        LYRIC_LINE(0),
        /** 续写歌词（追加到当前行末）。 */
        LYRIC_CONTINUE(1),
        /** 切换 ASCII 帧（text 为帧索引）。 */
        FRAME(2),
        /** 清空歌词区（保留当前 ASCII 帧）。 */
        CLEAR_LYRICS(3),
        /** credits 起点标记（无视觉变化）。 */
        CREDITS(5),
        /** 结束：保留最终歌词与图案，不自动关闭。 */
        END(9);

        private final int mode;

        CueType(int mode) {
            this.mode = mode;
        }

        public int mode() {
            return mode;
        }

        public static CueType ofMode(int mode) {
            for (CueType t : values()) {
                if (t.mode == mode) {
                    return t;
                }
            }
            throw new IllegalArgumentException("未知的时间轴 mode: " + mode);
        }
    }

    /** 彩蛋数据模型：一条时间轴事件（对外可序列化，供 Web 端使用）。 */
    public static final class TimelineCue {
        private final String text;
        /** 相对歌曲起播时刻的毫秒数；原始时间轴以百分之一秒为单位。 */
        private final int timeMs;
        private final double interval;
        private final int mode;
        private final CueType type;

        /**
         * @param text     歌词文本（FRAME 事件时为 ASCII 帧索引字符串）
         * @param timeCentiseconds 原始时间轴时间，单位为百分之一秒，且以整首歌开始为零点
         * @param interval 打字机间隔（秒/字）；&lt;0 表示按字数自动计算或整行显示
         * @param mode     0 换行歌词；1 续写歌词；2 切帧；3 清歌词；5 credits；9 结束
         */
        public TimelineCue(String text, int timeCentiseconds, double interval, int mode) {
            this.text = text;
            // 原始时间轴以 1/100 秒计时；背景音乐从 710（7.10 秒）开始。
            // 统一转换为相对歌曲起播点的毫秒数，以便直接对齐 audio.currentTime。
            this.timeMs = Math.max(0, (timeCentiseconds - MUSIC_START_CENTISECONDS) * 10);
            this.interval = interval;
            this.mode = mode;
            this.type = CueType.ofMode(mode);
        }

        public String getText() {
            return text;
        }

        public int getTimeMs() {
            return timeMs;
        }

        public double getInterval() {
            return interval;
        }

        public int getMode() {
            return mode;
        }

        public CueType getType() {
            return type;
        }
    }

    /**
     * 一帧 ASCII 图案的元数据：稳定编号、主题名、深拷贝的行数据、主体包围范围
     * （非空白字符的 [minRow,minCol,maxRow,maxCol] 闭区间）与目标主体比例。
     *
     * <p>主体估算比例 = (inkCols × cw) / (inkRows × lh)，其中 cw:lh = 1:2（经典终端字符格）。
     * 该比例是构图量化参考，不等同于含发光效果的像素包围盒。</p>
     */
    public static final class AsciiFrame {
        private final int id;
        private final String name;
        private final String[] lines;
        private final int rows;
        private final int cols;
        private final int[] inkBounds;
        private final double targetAspectRatio;
        private final double aspectTolerance;
        private final String description;

        AsciiFrame(int id, String name, String[] lines, double targetAspectRatio,
                   double aspectTolerance, String description) {
            this.id = id;
            this.name = name;
            this.lines = lines.clone(); // 深拷贝：外部无法改写内部字符行
            this.rows = lines.length;
            this.cols = lines[0].length();
            this.inkBounds = computeInkBounds(lines);
            this.targetAspectRatio = targetAspectRatio;
            this.aspectTolerance = aspectTolerance;
            this.description = description;
        }

        public int getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        /** 返回行数据的深拷贝（保留首尾空格，不 trim）。 */
        public String[] lines() {
            return lines.clone();
        }

        public int rows() {
            return rows;
        }

        public int cols() {
            return cols;
        }

        /** 主体包围范围 [minRow,minCol,maxRow,maxCol]，闭区间。 */
        public int[] inkBounds() {
            return inkBounds.clone();
        }

        public double targetAspectRatio() {
            return targetAspectRatio;
        }

        public double aspectTolerance() {
            return aspectTolerance;
        }

        public String description() {
            return description;
        }
    }

    // =========================================================================
    // ASCII art（40 宽 × 20 行）—— Portal / Aperture 片尾 credits 原始帧 a1..a10。
    // 来源：still_alive_credit.py 变量 a1..a10（ascii_art_width=40, ascii_art_height=20）。
    // 仅限本地展示，不作为公开分发默认资源（见 assets/NOTICE.md）。
    // =========================================================================
    private static final String[][] ASCII = {
        // 0（a1）
        {
            "              .,-:;//;:=,               ",
            "          . :H@@@MM@M#H/.,+%;,          ",
            "       ,/X+ +M@@M@MM%=,-%HMMM@X/,       ",
            "     -+@MM; #M@@MH+-,;XMMMM@MMMM@+-     ",
            "    ;@M@@M- XM@X;. -+XXXXXHHH@M@M#@/.   ",
            "  ,%MM@@MH ,@%=            .---=-=:=,.  ",
            "  =@#@@@MX .,              -%HX##%%%+;  ",
            " =-./@M@M$                  .;@MMMM@MM: ",
            " X@/ -#MM/                    .+MM@@@M$ ",
            ",@M@H: :@:                    . =X#@@@@-",
            ",@@@MMX, .                    /H- ;@M@M=",
            ".H@@@@M@+,                    %MM+..%#$.",
            " /MMMM@MMH/.                  XM@MH; =; ",
            "  /%+%#XHH@$=              , .H@@@@MX,  ",
            "   .=--------.           -%H.,@@@@@MX,  ",
            "   .%MM@@@HHHXX###%+= .:#MMX =M@@MM%.   ",
            "     =XMMM@MM@MM#H;,-+HMM@M+ /MMMX=     ",
            "       =%@M@M#@$-.=#@MM@@@M; %M%=       ",
            "         ,:+$+-,/H#MMMMMMM@= =,         ",
            "               =++%%%%+/:-.             ",
        },
        // 1（a2）
        {
            "             =+$HM####@H%;,             ",
            "          /H###############M$,          ",
            "          ,@################+           ",
            "           .H##############+            ",
            "             X############/             ",
            "              $##########/              ",
            "               %########/               ",
            "                /X/;;+X/                ",
            "                 -XHHX-                 ",
            "                ,######,                ",
            "#############X  .M####M.  X#############",
            "##############-   -//-   -##############",
            "X##############%,      ,+##############X",
            "-##############X        X##############-",
            " %############%          %############% ",
            "  %##########;            ;##########%  ",
            "   ;#######M=              =M#######;   ",
            "    .+M###@,                ,@###M+.    ",
            "       :XH.                  .HX:       ",
            "                                        ",
        },
        // 2（a3）
        {
            "                 =/;;/-                 ",
            "                +:    //                ",
            "               /;      /;               ",
            "              -X        H.              ",
            ".//;;;:;;-,   X=        :+   .-;:=;:;%;.",
            "M-       ,=;;;#:,      ,:#;;:=,       ,@",
            ":%           :%.=/++++/=.$=           %=",
            " ,%;         %/:+/;,,/++:+/         ;+. ",
            "   ,+/.    ,;@+,        ,%H;,    ,/+,   ",
            "      ;+;;/= @.  .H##X   -X :///+;      ",
            "      ;+=;;;.@,  .XM@$.  =X.//;=%/.     ",
            "   ,;:      :@%=        =$H:     .+%-   ",
            " ,%=         %;-///==///-//         =%, ",
            ";+           :%-;;;:;;;;-X-           +:",
            "@-      .-;;;;M-        =M/;;;-.      -X",
            " :;;::;;-.    %-        :+    ,-;;-;:== ",
            "              ,X        H.              ",
            "               ;/      %=               ",
            "                //    +;                ",
            "                 ,////,                 ",
        },
        // 3（a4）
        {
            "                          .,---.        ",
            "                        ,/XM#MMMX;,     ",
            "                      -%##########M%,   ",
            "                     -@######%  $###@=  ",
            "      .,--,         -H#######$   $###M: ",
            "   ,;$M###MMX;     .;##########$;HM###X=",
            " ,/@##########H=      ;################+",
            "-+#############M/,      %##############+",
            "%M###############=      /##############:",
            "H################      .M#############;.",
            "@###############M      ,@###########M:. ",
            "X################,      -$=X#######@:   ",
            "/@##################%-     +######$-    ",
            ".;##################X     .X#####+,     ",
            " .;H################/     -X####+.      ",
            "   ,;X##############,       .MM/        ",
            "      ,:+$H@M#######M#$-    .$$=        ",
            "           .,-=;+$@###X:    ;/=.        ",
            "                  .,/X$;   .::,         ",
            "                      .,    ..          ",
        },
        // 4（a5）
        {
            "            .+                          ",
            "             /M;                        ",
            "              H#@:              ;,      ",
            "              -###H-          -@/       ",
            "               %####$.  -;  .%#X        ",
            "                M#####+;#H :M#M.        ",
            "..          .+/;%#########X###-         ",
            " -/%H%+;-,    +##############/          ",
            "    .:$M###MH$%+############X  ,--=;-   ",
            "        -/H#####################H+=.    ",
            "           .+#################X.        ",
            "         =%M####################H;.     ",
            "            /@###############+;;/%%;,   ",
            "         -%###################$.        ",
            "       ;H######################M=       ",
            "    ,%#####MH$%;+#####M###-/@####%      ",
            "  :$H%+;=-      -####X.,H#   -+M##@-    ",
            " .              ,###;    ;      =$##+   ",
            "                .#H,               :XH, ",
            "                 +                   .;-",
        },
        // 5（a6）
        {
            "                     -$-                ",
            "                    .H##H,              ",
            "                   +######+             ",
            "                .+#########H.           ",
            "              -$############@.          ",
            "            =H###############@  -X:     ",
            "          .$##################:  @#@-   ",
            "     ,;  .M###################;  H###;  ",
            "   ;@#:  @###################@  ,#####: ",
            " -M###.  M#################@.  ;######H ",
            " M####-  +###############$   =@#######X ",
            " H####$   -M###########+   :#########M, ",
            "  /####X-   =########%   :M########@/.  ",
            "    ,;%H@X;   .$###X   :##MM@%+;:-      ",
            "                 ..                     ",
            "  -/;:-,.              ,,-==+M########H ",
            " -##################@HX%%+%%$%%%+:,,    ",
            "   .-/H%%%+%%$H@###############M@+=:/+: ",
            "/XHX%:#####MH%=    ,---:;;;;/%%XHM,:###$",
            "$@#MX %+;-                           .  ",
        },
        // 6（a7）
        {
            "                                     :X-",
            "                                  :X### ",
            "                                ;@####@ ",
            "                              ;M######X ",
            "                            -@########$ ",
            "                          .$##########@ ",
            "                         =M############-",
            "                        +##############$",
            "                      .H############$=. ",
            "         ,/:         ,M##########M;.    ",
            "      -+@###;       =##########M;       ",
            "   =%M#######;     :#########M/         ",
            "-$M###########;   :#########/           ",
            " ,;X###########; =########$.            ",
            "     ;H#########+#######M=              ",
            "       ,+##############+                ",
            "          /M#########@-                 ",
            "            ;M######%                   ",
            "              +####:                    ",
            "               ,$M-                     ",
        },
        // 7（a8）
        {
            "           .-;+$XHHHHHHX$+;-.           ",
            "        ,;X@@X%/;=----=:/%X@@X/,        ",
            "      =$@@%=.              .=+H@X:      ",
            "    -XMX:                      =XMX=    ",
            "   /@@:                          =H@+   ",
            "  %@X,                            .$@$  ",
            " +@X.                               $@% ",
            "-@@,                                .@@=",
            "%@%                                  +@$",
            "H@:                                  :@H",
            "H@:         :HHHHHHHHHHHHHHHHHHX,    =@H",
            "%@%         ;@M@@@@@@@@@@@@@@@@@H-   +@$",
            "=@@,        :@@@@@@@@@@@@@@@@@@@@@= .@@:",
            " +@X        :@@@@@@@@@@@@@@@M@@@@@@:%@% ",
            "  $@$,      ;@@@@@@@@@@@@@@@@@M@@@@@@$. ",
            "   +@@HHHHHHH@@@@@@@@@@@@@@@@@@@@@@@+   ",
            "    =X@@@@@@@@@@@@@@@@@@@@@@@@@@@@X=    ",
            "      :$@@@@@@@@@@@@@@@@@@@M@@@@$:      ",
            "        ,;$@@@@@@@@@@@@@@@@@@X/-        ",
            "           .-;+$XXHHHHHX$+;-.           ",
        },
        // 8（a9）
        {
            "            ,:/+/-                      ",
            "            /M/              .,-=;//;-  ",
            "       .:/= ;MH/,    ,=/+%$XH@MM#@:     ",
            "      -$##@+$###@H@MMM#######H:.    -/H#",
            " .,H@H@ X######@ -H#####@+-     -+H###@ ",
            "  .,@##H;      +XM##M/,     =%@###@X;-  ",
            "X%-  :M##########$.    .:%M###@%:       ",
            "M##H,   +H@@@$/-.  ,;$M###@%,          -",
            "M####M=,,---,.-%%H####M$:          ,+@##",
            "@##################@/.         :%H##@$- ",
            "M###############H,         ;HM##M$=     ",
            "#################.    .=$M##M$=         ",
            "################H..;XM##M$=          .:+",
            "M###################@%=           =+@MH%",
            "@################M/.          =+H#X%=   ",
            "=+M##############M,       -/X#X+;.      ",
            "  .;XM##########H=    ,/X#H+:,          ",
            "     .=+HM######M+/+HM@+=.              ",
            "         ,:/%XM####H/.                  ",
            "              ,.:=-.                    ",
        },
        // 9（a10）
        {
            "       #+ @      # #              M#@   ",
            " .    .X  X.%##@;# #   +@#######X. @#%  ",
            "   ,==.   ,######M+  -#####%M####M-    #",
            "  :H##M%:=##+ .M##M,;#####/+#######% ,M#",
            " .M########=  =@#@.=#####M=M#######=  X#",
            " :@@MMM##M.  -##M.,#######M#######. =  M",
            "             @##..###:.    .H####. @@ X,",
            "   ############: ###,/####;  /##= @#. M ",
            "           ,M## ;##,@#M;/M#M  @# X#% X# ",
            ".%=   ######M## ##.M#:   ./#M ,M #M ,#$ ",
            "##/         $## #+;#: #### ;#/ M M- @# :",
            "#+ #M@MM###M-;M #:$#-##$H# .#X @ + $#. #",
            "      ######/.: #%=# M#:MM./#.-#  @#: H#",
            "+,.=   @###: /@ %#,@  ##@X #,-#@.##% .@#",
            "#####+;/##/ @##  @#,+       /#M    . X, ",
            "   ;###M#@ M###H .#M-     ,##M  ;@@; ###",
            "   .M#M##H ;####X ,@#######M/ -M###$  -H",
            "    .M###%  X####H  .@@MM@;  ;@#M@      ",
            "      H#M    /@####/      ,++.  / ==-,  ",
            "               ,=/:, .+X@MMH@#H  #####$=",
        },
    };

    /** 十帧元数据：id、主题名、目标主体比例、允许误差、辨识目标。 */
    private static final List<AsciiFrame> FRAMES = List.of(
        new AsciiFrame(0, "GLaDOS 核心眼", ASCII[0], 1.00, 0.15,
                "圆环 + 中心机械结构"),
        new AsciiFrame(1, "Companion Cube 井字块", ASCII[1], 1.00, 0.15,
                "大方块 + 井字格"),
        new AsciiFrame(2, "示意图",       ASCII[2], 1.00, 0.15,
                "节点/连线示意图"),
        new AsciiFrame(3, "菱形构造",     ASCII[3], 1.00, 0.15,
                "##### 菱形块"),
        new AsciiFrame(4, "斜线构造",     ASCII[4], 1.00, 0.15,
                "##### 斜向带"),
        new AsciiFrame(5, "菱形构造二",   ASCII[5], 1.00, 0.15,
                "##### 菱形块（第二段）"),
        new AsciiFrame(6, "斜楼梯",       ASCII[6], 1.00, 0.15,
                "##### 斜向阶梯"),
        new AsciiFrame(7, "中央核心",     ASCII[7], 1.00, 0.15,
                "圆环 + 嵌套内核"),
        new AsciiFrame(8, "井字带",       ASCII[8], 1.00, 0.15,
                "##### 井字形带"),
        new AsciiFrame(9, "片尾文字",     ASCII[9], 1.00, 0.15,
                "credits 文字列"));

    // =========================================================================
    // 歌词时间轴（Still Alive —— 版权归 Jonathan Coulton / Valve Software）
    // 时间戳沿用参考音频已校准的百分之一秒值，仅做单位换算；不按总时长缩放。
    // =========================================================================
    private static final TimelineCue[] TIMELINE = {
        new TimelineCue("This was a triumph.",                      730,  2.0,  0),
        new TimelineCue("",                                          930,  0,    5), // credits start
        new TimelineCue("I'm making a note here:",                 1123,  2.0,  0),
        new TimelineCue("HUGE SUCCESS.",                           1347,  1.7,  0),
        new TimelineCue("It's hard to overstate",                  1627,  -1,   0),
        new TimelineCue("my satisfaction.",                        1873,  2.6,  0),
        new TimelineCue("Aperture Science",                        2350,  1.8,  0),
        new TimelineCue("0",                                       2350,  0,    2), // ASCII 0
        new TimelineCue("We do what we must",                      2733,  1.6,  0),
        new TimelineCue("because we can.",                         2910,  1.5,  0),
        new TimelineCue("For the good of all of us.",              3237,  -1,   0),
        new TimelineCue("1",                                       3500,  0,    2), // ASCII 1
        new TimelineCue("Except the ones who are dead.",           3567,  -1,   0),
        new TimelineCue("0",                                       3717,  0,    2), // ASCII 2
        new TimelineCue("But there's no sense crying",             3787,  -1,   0),
        new TimelineCue("over every mistake.",                     3973,  1.77, 0),
        new TimelineCue("You just keep on trying",                 4170,  -1,   0),
        new TimelineCue("till you run out of cake.",               4370,  -1,   0),
        new TimelineCue("2",                                       4500,  0,    2), // ASCII 3
        new TimelineCue("And the Science gets done.",              4570,  -1,   0),
        new TimelineCue("And you make a neat gun.",                4767,  -1,   0),
        new TimelineCue("0",                                       4903,  0,    2), // ASCII 0
        new TimelineCue("For the people who are",                  4973,  -1,   0),
        new TimelineCue("still alive.",                            5110,  1.6,  1),
        new TimelineCue("",                                        5353,  0,    3), // clear lyrics
        new TimelineCue("I'm not even angry.",                     5900,  1.86, 0),
        new TimelineCue("I'm being so sincere right now.",         6320,  -1,   0),
        new TimelineCue("Even though you broke my heart.",          6827,  -1,   0),
        new TimelineCue("3",                                       7020,  0,    2), // ASCII 4
        new TimelineCue("And killed me.",                          7170,  1.43, 0),
        new TimelineCue("4",                                       7300,  0,    2), // ASCII 5
        new TimelineCue("And tore me to pieces.",                  7500,  1.83, 0),
        new TimelineCue("And threw every piece into a fire.",      7900,  1.8,  0),
        new TimelineCue("5",                                       8080,  0,    2), // ASCII 1
        new TimelineCue("As they burned it hurt because",          8430,  -1,   0),
        new TimelineCue("6",                                       8690,  0,    2), // ASCII 3
        new TimelineCue("I was so happy for you!",                 8760,  1.67, 0),
        new TimelineCue("Now, these points of data",               8960,  -1,   0),
        new TimelineCue("make a beautiful line.",                  9167,  -1,   0),
        new TimelineCue("And we're out of beta.",                  9357,  -1,   0),
        new TimelineCue("We're releasing on time.",                9560,  -1,   0),
        new TimelineCue("4",                                       9700,  0,    2), // ASCII 5
        new TimelineCue("So I'm GLaD I got burned.",               9770,  -1,   0),
        new TimelineCue("2",                                       9913,  0,    2), // ASCII 2
        new TimelineCue("Think of all the things we learned",      9983,  -1,   0),
        new TimelineCue("0",                                      10120,  0,    2), // ASCII 0
        new TimelineCue("For the people who are",                 10190,  -1,   0),
        new TimelineCue("Still alive.",                          10327,  1.8,  0),
        new TimelineCue("",                                      10603,  0,    3), // clear lyrics
        new TimelineCue("Go ahead and leave me.",                 11130,  0.5,  0),
        new TimelineCue("I think I'd prefer to stay inside.",     11507,  1.13, 0),
        new TimelineCue("Maybe you'll find someone else",         12037,  -1,   0),
        new TimelineCue("To help you.",                          12390,  1.23, 0),
        new TimelineCue("Maybe Black Mesa...",                   12737,  2.7,  0),
        new TimelineCue("7",                                      12787,  0,    2), // ASCII 7 (a8)
        new TimelineCue("THAT WAS A JOKE. HAHA. FAT CHANCE.",    13137,  1.1,  0),
        new TimelineCue("Anyway, this cake is great.",           13620,  -1,   0),
        new TimelineCue("8",                                     13670,  0,    2), // ASCII 0
        new TimelineCue("It's so delicious and moist.",          13740,  -1,   0),
        new TimelineCue("9",                                     14123,  0,    2), // ASCII 4
        new TimelineCue("Look at me still talking",              14193,  -1,   0),
        new TimelineCue("1",                                     14320,  0,    2), // ASCII 1
        new TimelineCue("when there's science to do.",           14390,  -1,   0),
        new TimelineCue("0",                                     14527,  0,    2), // ASCII 0
        new TimelineCue("When I look out there,",                14597,  -1,   0),
        new TimelineCue("It makes me GLaD I'm not you.",         14767,  -1,   0),
        new TimelineCue("2",                                     14913,  0,    2), // ASCII 2
        new TimelineCue("I've experiments to run.",              14983,  -1,   0),
        new TimelineCue("4",                                     15120,  0,    2), // ASCII 5
        new TimelineCue("There is research to be done.",         15190,  -1,   0),
        new TimelineCue("0",                                     15320,  0,    2), // ASCII 0
        new TimelineCue("On the people who are",                 15390,  -1,   0),
        new TimelineCue("still alive.",                          15553,  2.0,  0),
        new TimelineCue("",                                      15697,  0,    3), // clear lyrics
        new TimelineCue("PS: And believe me I am still alive.",  15757,  1.13, 0),
        new TimelineCue("PPS: I'm doing Science and I'm",        16150,  -1,   0),
        new TimelineCue("still alive.",                          16363,  1.13, 0),
        new TimelineCue("PPPS: I feel FANTASTIC and I'm",        16550,  -1,   0),
        new TimelineCue("still alive.",                          16760,  -1,   0),
        new TimelineCue("While you're dying I'll be",            16993,  -1,   0),
        new TimelineCue("still alive.",                          17157,  -1,   0),
        new TimelineCue("And when you're dead I will be",        17367,  -1,   0),
        new TimelineCue("still alive.",                          17550,  1.13, 0),
        new TimelineCue("STILL ALIVE",                           17760,  1.13, 0),
        // 注意：结尾不再补一条「清屏」事件，否则会抹掉最终歌词「STILL ALIVE」，
        // 让结束画面只剩图案；结束画面应保留最终文字与图案。
        new TimelineCue("",                                      18500,  0,    9), // end
    };

    // =========================================================================
    // 对外数据访问（供 CLI 测试与 Web 端使用）
    // =========================================================================

    /** 数据 schema 版本（供 Web 端下发）。 */
    public static int schemaVersion() {
        return SCHEMA_VERSION;
    }

    /** 时间基准声明（供 Web 端下发）。 */
    public static String clockBasis() {
        return CLOCK_BASIS;
    }

    /** 轨道档案（供 Web 端下发）。 */
    public static String trackProfile() {
        return TRACK_PROFILE;
    }

    /** 供测试使用：ASCII 图案数据（package-private，深拷贝，不对外暴露可变数组）。 */
    static String[][] asciiArt() {
        return deepCopy(ASCII);
    }

    /** 供测试使用：ASCII 图案的固定列宽（package-private）。 */
    static int asciiCols() {
        return ASCII_COLS;
    }

    /** 供 Web 端使用：ASCII 图案数据（深拷贝）。 */
    public static String[][] asciiFrames() {
        return deepCopy(ASCII);
    }

    /** 供 Web 端使用：ASCII 图案的固定列宽。 */
    public static int asciiFrameCols() {
        return ASCII_COLS;
    }

    /** 供 Web 端使用：十帧元数据（不可变）。 */
    public static List<AsciiFrame> frames() {
        return FRAMES;
    }

    /** 供 Web 端使用：歌词时间轴（不可变）。 */
    public static List<TimelineCue> timeline() {
        return List.of(TIMELINE);
    }

    /**
     * 供 CLI 使用：查找本地音频文件（不存在返回 null）。
     *
     * <p>候选依次为：{@code ~/.glados/workspace/easter-egg/still-alive.mp3} 与当前目录
     * 下的 {@code still-alive.mp3}。Web 端不走此方法（见 {@link #findAudioIn(Path)}）。</p>
     */
    public static Path findAudio() {
        String home = System.getProperty("user.home");
        Path[] candidates = {
            Paths.get(home, ".glados", "workspace", "easter-egg", "still-alive.mp3"),
            Paths.get("still-alive.mp3"),
        };
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 供 Web 端使用：在<b>受控目录</b>内查找固定文件名 {@code still-alive.mp3}。
     *
     * <p>解析真实路径并校验其仍落在受控目录内、文件名为精确匹配，拒绝越界符号链接。
     * 不接受任何请求参数，杜绝路径穿越。不自动使用当前工作目录候选文件。</p>
     *
     * @param dir 受控目录（通常为 {@code ~/.glados/workspace/easter-egg}）
     * @return 安全解析后的音频文件路径；不存在或越界返回 {@code null}
     */
    public static Path findAudioIn(Path dir) {
        if (dir == null) {
            return null;
        }
        try {
            Path realDir = dir.toRealPath();
            Path candidate = realDir.resolve("still-alive.mp3");
            if (!Files.isRegularFile(candidate)) {
                return null;
            }
            Path realFile = candidate.toRealPath();
            // 真实路径必须仍位于受控目录内（拒绝符号链接越界）且文件名精确匹配。
            if (!realFile.getParent().equals(realDir) || !"still-alive.mp3".equals(realFile.getFileName().toString())) {
                return null;
            }
            return realFile;
        } catch (IOException e) {
            return null;
        }
    }

    private static String[][] deepCopy(String[][] src) {
        String[][] out = new String[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i].clone();
        }
        return out;
    }

    /** 计算非空白字符的主体包围范围 [minRow,minCol,maxRow,maxCol]（闭区间）。 */
    private static int[] computeInkBounds(String[] lines) {
        int minR = Integer.MAX_VALUE;
        int minC = Integer.MAX_VALUE;
        int maxR = -1;
        int maxC = -1;
        for (int r = 0; r < lines.length; r++) {
            for (int c = 0; c < lines[r].length(); c++) {
                if (lines[r].charAt(c) != ' ') {
                    if (r < minR) minR = r;
                    if (r > maxR) maxR = r;
                    if (c < minC) minC = c;
                    if (c > maxC) maxC = c;
                }
            }
        }
        return new int[]{minR, minC, maxR, maxC};
    }

    // =========================================================================
    // 终端渲染
    // =========================================================================

    /** CLI 独立紧凑帧（32×12）：完整构图，不截取公共 40×20 帧。 */
    private static final String[][] CLI_COMPACT = {
        {
            "               .----------.     ",
            "          .-##############-.    ",
            "       .####/    /##########.   ",
            "      ####/    /####/    /####  ",
            "     ####    /####/    /######  ",
            "     ###   /####/    /########  ",
            "     ########/    /####/   ###  ",
            "     ######/    /####/    ####  ",
            "      ####/    /####/    ####   ",
            "        ##########/    /####    ",
            "           -##############-     ",
            "                ----------      ",
        },
        {
            "                 ########       ",
            "                ##########      ",
            "                 ########       ",
            "                   ######       ",
            "                    ####        ",
            "                      ##        ",
            "                    (##)        ",
            "    #########        #########  ",
            "     ########        ########   ",
            "       ######          ######   ",
            "          ###            ###    ",
            "             #            #     ",
        },
        {
            "                    .--.        ",
            "           .---./    \\.---.     ",
            "        /     /      \\     \\    ",
            "       /     /        \\     \\   ",
            "        \\   /   .##.   \\   /    ",
            "         \\ /    ####    \\ /     ",
            "           X     ####     X     ",
            "         / \\    `##`    / \\     ",
            "        /   \\          /   \\    ",
            "        \\    \\        /    /    ",
            "           `---\\      /---`     ",
            "                    `--`        ",
        },
        {
            "         .----.      .----.     ",
            "      .########.  .########.    ",
            "     ###########  ##########    ",
            "     ##########/ /##########    ",
            "       ########/ /##########    ",
            "        ######/ /##########     ",
            "          #####\\ \\########      ",
            "            #####\\ \\######      ",
            "              ###/ /#####       ",
            "                 / /####        ",
            "                  / /##         ",
            "                     #          ",
        },
        {
            "                       #        ",
            "     \\          ###         /   ",
            "      ####     #####     ####   ",
            "        #####################   ",
            "           #################    ",
            "    ##########################  ",
            "           #################    ",
            "        #####################   ",
            "      ####     #####     ####   ",
            "     /          ###          \\  ",
            "                       #        ",
            "                       |        ",
        },
        {
            "                      /\\        ",
            "                     /##\\       ",
            "                /\\ /####\\       ",
            "               /##/######\\      ",
            "           /\\/###########\\      ",
            "         /################\\     ",
            "        /##################\\    ",
            "        |#####/\\###########|    ",
            "         \\###/  \\#########/     ",
            "           \\#|    |#######/     ",
            "              \\    /#####/      ",
            "                `--------`      ",
        },
        {
            "                           ##   ",
            "                         ####   ",
            "                       ######   ",
            "                      ######    ",
            "                     ######     ",
            "            ##      ######      ",
            "           ######  ######       ",
            "              ##########        ",
            "                 ######         ",
            "                    ##          ",
            "                     #          ",
            "                                ",
        },
        {
            "               .----------.     ",
            "          .-##          ##-.    ",
            "       .##                ##.   ",
            "      ##                    ##  ",
            "    ##                      ##  ",
            "    ##       #################  ",
            "    ##       #################  ",
            "    ##       ##             ##  ",
            "      ##      ##            ##  ",
            "       .##    ##          ##.   ",
            "          -################-    ",
            "                ----------      ",
        },
        {
            "                      |         ",
            "                     (*)        ",
            "                 ___|___        ",
            "             .###########.      ",
            "          .###############.     ",
            "        |#################|     ",
            "        |----~~~~~~~~~----|     ",
            "        |#################|     ",
            "        |#################|     ",
            "        `#################`     ",
            "          \\_______________/     ",
            "             =============      ",
        },
        {
            "             .------------.     ",
            "          /    ________    \\    ",
            "         |    /  ####  \\    |   ",
            "         |   |   (O)   |   |    ",
            "           \\   \\______/   /     ",
            "             `------------`     ",
            "                    ||||        ",
            "             _____||||_____     ",
            "           /##############\\     ",
            "          /##/   ||||   \\##\\    ",
            "        /##/    ||||    \\##\\    ",
            "                    ||||        ",
        },
    };

    static String[] cliArt(int frame, CliEggLayout layout) {
        int index = Math.max(0, Math.min(frame, ASCII.length - 1));
        return (layout.mode() == CliEggLayout.Mode.STANDARD ? ASCII[index] : CLI_COMPACT[index]).clone();
    }

    private static final String ESC = "\u001b";
    private static final String[] SYSTEM_INFO = {
            "system:  GLaDOS",
            "update:  v2.6.0",
            "core:    Java 17+",
            "profile: Genetic Lifeform and Disk Operating System",
            "engine:  ReAct",
            "harness: LOOP / GRAPH",
            "         MICROKERNEL / MULTI_AGENT",
            "models:  OpenAI-compatible",
            "skills:  Markdown-defined",
            "plugins: OpenClaw-compatible",
            "release: v2.6.0",
            "feature: stream recovery",
            "feature: async image tasks"
    };

    public static boolean isAnsiTerminal() {
        String term = System.getenv("TERM");
        if (term != null && term.toLowerCase(Locale.ROOT).contains("dumb")) {
            return false;
        }
        return System.console() != null;
    }

    public static List<String> systemInfoLines() { return List.of(SYSTEM_INFO.clone()); }

    public int play(boolean enableSound, boolean enableStay) throws IOException {
        TerminalSize size = readTermSize();
        CliEggLayout layout = CliEggLayout.choose(size.columns(), size.rows());
        TerminalRenderer renderer = new TerminalRenderer(layout);
        Process audioProcess = null;
        boolean entered = false;
        try {
            write(ESC + "[?1049h" + ESC + "[?25l" + ESC + "[2J");
            entered = true;
            if (enableSound) {
                Path mp3 = findAudio();
                if (mp3 != null) {
                    try { audioProcess = startAudio(mp3); }
                    catch (IOException e) { renderer.notice = "audio: unavailable"; }
                }
            }
            long startMs = System.currentTimeMillis();
            int current = 0;
            List<String> lyrics = new ArrayList<>();
            int infoPage = 0;
            while (current < TIMELINE.length && TIMELINE[current].mode != 9) {
                long now = System.currentTimeMillis() - startMs;
                TimelineCue cue = TIMELINE[current];
                if (now <= cue.timeMs) { Thread.sleep(20); continue; }
                TerminalSize latest = readTermSize();
                CliEggLayout latestLayout = CliEggLayout.choose(latest.columns(), latest.rows());
                if (!latestLayout.toString().equals(layout.toString())) {
                    layout = latestLayout;
                    renderer = new TerminalRenderer(layout);
                }
                if (cue.mode == 0) lyrics.add(cue.text);
                else if (cue.mode == 1) {
                    if (lyrics.isEmpty()) lyrics.add("");
                    int last = lyrics.size() - 1;
                    lyrics.set(last, lyrics.get(last) + cue.text);
                } else if (cue.mode == 2) renderer.frameIndex = parseFrameIndex(cue.text, renderer.frameIndex);
                else if (cue.mode == 3) lyrics.clear();
                else if (cue.mode == 5) infoPage++;
                renderer.renderFrame(lyrics, infoPage, false);
                current++;
            }
            renderer.renderFrame(lyrics, infoPage, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (audioProcess != null && audioProcess.isAlive()) audioProcess.destroy();
            if (entered) write(ESC + "[0m" + ESC + "[?25h" + ESC + "[?1049l");
        }
        if (!enableStay) return 0;
        System.out.println();
        System.out.println("This was a triumph.  (Enter to exit)");
        try { System.in.read(); } catch (IOException ignored) { }
        return 0;
    }

    private static int parseFrameIndex(String text, int fallback) {
        try { int i = Integer.parseInt(text.trim()); return i >= 0 && i < ASCII.length ? i : fallback; }
        catch (NumberFormatException e) { return fallback; }
    }

    private record TerminalSize(int columns, int rows) { }

    private TerminalSize readTermSize() { return new TerminalSize(envInt("COLUMNS", 80), envInt("LINES", 24)); }
    private int envInt(String name, int fallback) {
        try { String v = System.getenv(name); return v == null ? fallback : Integer.parseInt(v.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }
    private int readTermCols() { return readTermSize().columns(); }

    static String renderPreview(int columns, int rows, int frame, List<String> lyrics) {
        StillAlivePlayer player = new StillAlivePlayer();
        TerminalRenderer renderer = player.new TerminalRenderer(CliEggLayout.choose(columns, rows));
        renderer.frameIndex = frame;
        return renderer.buildFrame(lyrics, 0, false);
    }

    private final class TerminalRenderer {
        private final CliEggLayout layout;
        private int frameIndex;
        private String notice = "";
        private StringBuilder output;
        private TerminalRenderer(CliEggLayout layout) { this.layout = layout; }

        private void renderFrame(List<String> lyrics, int infoPage, boolean ended) {
            write(buildFrame(lyrics, infoPage, ended));
        }

        private String buildFrame(List<String> lyrics, int infoPage, boolean ended) {
            output = new StringBuilder(ESC + "[2J" + ESC + "[H");
            drawBorder();
            if (layout.mode() == CliEggLayout.Mode.TOO_SMALL) {
                renderAt(2, 2, "terminal: window too small");
                renderAt(2, 3, "resize to continue the visual layout");
                drawLyrics(lyrics, 2, 5, Math.max(1, layout.columns() - 4));
                return output.toString();
            }
            if (layout.split()) {
                drawLyrics(lyrics, 2, 2, layout.leftWidth() - 2);
                drawInfo(infoPage, layout.rightX() + 2, 2, layout.rightWidth() - 3);
                drawArt();
            } else {
                // 窄而高：歌词、短系统信息、图案上下排列，避免信息页覆盖 ASCII。
                drawLyrics(lyrics, 2, 2, layout.lyricWidth());
                drawInfo(infoPage, 2, 9, layout.rightWidth() - 2);
                drawArt();
            }
            if (!notice.isEmpty()) renderAt(2, Math.max(2, layout.rows() - 1), notice);
            if (ended) renderAt(Math.max(2, layout.columns() - 22), Math.max(2, layout.rows() - 1), "Enter: exit");
            return output.toString();
        }

        private void drawBorder() {
            int w = layout.columns(), h = layout.rows();
            renderAt(1, 1, "+" + "-".repeat(Math.max(0, w - 2)) + "+");
            renderAt(1, h, "+" + "-".repeat(Math.max(0, w - 2)) + "+");
            for (int y = 2; y < h; y++) { renderAt(1, y, "|"); renderAt(w, y, "|"); }
            if (layout.split()) for (int y = 2; y < h; y++) renderAt(layout.dividerX(), y, "|");
        }

        private void drawLyrics(List<String> lyrics, int x, int y, int width) {
            int end = layout.split() || !layout.canRenderArt() ? layout.rows() - 2 : 7;
            List<String> wrapped = new ArrayList<>();
            for (String lyric : lyrics) wrapped.addAll(wrap(lyric, width));
            int from = Math.max(0, wrapped.size() - Math.max(1, end - y + 1));
            int line = y;
            for (int i = from; i < wrapped.size() && line <= end; i++) renderAt(x, line++, wrapped.get(i));
            if (line <= end) renderAt(Math.min(layout.columns() - 1, x + Math.max(0, width - 1)), line, "█");
        }

        private void drawInfo(int page, int x, int y, int width) {
            int pageSize = layout.mode() == CliEggLayout.Mode.STACKED ? 3
                    : (layout.mode() == CliEggLayout.Mode.COMPACT ? 4 : 7);
            int pages = Math.max(1, (SYSTEM_INFO.length + pageSize - 1) / pageSize);
            int start = Math.floorMod(page, pages) * pageSize;
            for (int i = start; i < Math.min(SYSTEM_INFO.length, start + pageSize) && y < layout.rows() - 1; i++)
                renderAt(x, y++, clip(SYSTEM_INFO[i], width));
        }

        private void drawArt() {
            if (!layout.canRenderArt()) return;
            String[] art = cliArt(frameIndex, layout);
            for (int row = 0; row < art.length; row++) {
                renderAt(layout.artX(), layout.artY() + row, art[row]);
            }
        }

        private void renderAt(int x, int y, String text) {
            if (x < 1 || y < 1 || x > layout.columns() || y > layout.rows()) return;
            int available = layout.columns() - x + 1;
            String safe = text.length() <= available ? text : text.substring(0, available);
            output.append(ESC).append("[").append(y).append(';').append(x).append('H').append(safe);
        }

        private List<String> wrap(String value, int width) {
            if (value == null || value.isEmpty()) return List.of("");
            List<String> parts = new ArrayList<>(); int w = Math.max(1, width);
            for (int i = 0; i < value.length(); i += w) parts.add(value.substring(i, Math.min(value.length(), i + w)));
            return parts;
        }
        private String clip(String value, int width) {
            int w = Math.max(1, width); return value.length() <= w ? value : value.substring(0, Math.max(0, w - 1)) + "…";
        }
    }

    private void writeAt(int x, int y, String text) { write(ESC + "[" + Math.max(1, y) + ";" + Math.max(1, x) + "H" + text); }
    private void write(String s) { System.out.print(s); System.out.flush(); }

    private Process startAudio(Path mp3) throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        ProcessBuilder pb;
        if (os.contains("mac")) pb = new ProcessBuilder("afplay", mp3.toString());
        else if (os.contains("win")) pb = new ProcessBuilder("powershell", "-c", "(New-Object Media.SoundPlayer '" + mp3 + "').PlaySync()");
        else pb = new ProcessBuilder("ffplay", "-nodisp", "-autoexit", mp3.toString());
        pb.redirectErrorStream(true); return pb.start();
    }
}
