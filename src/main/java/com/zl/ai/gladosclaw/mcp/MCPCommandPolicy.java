package com.zl.ai.gladosclaw.mcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * MCP stdio 启动策略（SEC-P2-05）。
 *
 * <p>MCP stdio 服务器本质上就是"按配置启动任意本地进程"，是本项目影响面最大的
 * 执行入口。仅做传输类型白名单（sse / streamable-http / stdio）不等价于可执行文件
 * 白名单，因此这里补上两道控制：</p>
 *
 * <ol>
 *   <li><strong>危险环境变量拦截（始终生效）</strong>：{@code LD_PRELOAD}、
 *       {@code DYLD_INSERT_LIBRARIES}、{@code PATH}、{@code NODE_OPTIONS}、
 *       {@code JAVA_TOOL_OPTIONS} 等可以在不改变 command 的情况下把进程劫持到
 *       任意代码，必须无条件拒绝；</li>
 *   <li><strong>可执行文件白名单（按暴露面启用）</strong>：当网关监听非回环地址、
 *       或认证被关闭时，说明实例面向他人开放，此时 command 必须命中白名单
 *       （名称 + 所在目录双重校验）。</li>
 * </ol>
 *
 * <p>暴露面分级由 {@link #resolveStrict} 决定，配置里也允许用
 * {@code commandPolicy} 显式覆盖为 {@code strict} / {@code off}。</p>
 */
public final class MCPCommandPolicy {

    /** 内置允许的可执行文件名（常见 MCP 服务器运行时）。 */
    public static final Set<String> DEFAULT_ALLOWED_COMMANDS = Set.of(
            "node", "npx", "npm", "pnpm", "yarn", "bun", "deno",
            "python", "python3", "uv", "uvx", "pipx",
            "docker", "podman", "java",
            "go", "ruby", "dotnet");

    /** 内置允许的可执行文件目录。 */
    public static final Set<String> DEFAULT_ALLOWED_DIRS = Set.of(
            "/usr/bin", "/usr/local/bin", "/opt/homebrew/bin", "/opt/local/bin", "/bin");

    /**
     * 危险环境变量：注入后可劫持进程加载任意代码，无论是否严格模式一律拒绝。
     * 名称按大小写不敏感比较。
     */
    public static final Set<String> BLOCKED_ENV_VARS = Set.of(
            "ld_preload", "ld_library_path", "ld_audit",
            "dyld_insert_libraries", "dyld_library_path", "dyld_framework_path",
            "path", "node_options", "node_path",
            "pythonpath", "pythonstartup", "pythonhome",
            "java_tool_options", "_java_options", "java_home", "classpath",
            "bash_env", "env", "perl5lib", "rubyopt", "gem_home",
            "comspec", "pathext");

    private MCPCommandPolicy() {}

    /** 策略判定结果。 */
    public record Decision(boolean allowed, String reason) {
        public static Decision allow() {
            return new Decision(true, "ok");
        }

        public static Decision deny(String reason) {
            return new Decision(false, reason);
        }
    }

    /** 显式策略模式。 */
    public enum Mode {
        /** 依据暴露面自动决定。 */
        AUTO,
        /** 始终启用可执行文件白名单。 */
        STRICT,
        /** 关闭白名单（仅保留危险环境变量拦截）。 */
        OFF;

        /** 解析配置字符串，非法值回退 AUTO。 */
        public static Mode parse(String value) {
            if (value == null || value.isBlank()) {
                return AUTO;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "strict" -> STRICT;
                case "off" -> OFF;
                default -> AUTO;
            };
        }
    }

    /**
     * 决定是否启用严格白名单。
     *
     * <p>触发严格模式的任一条件即收紧：监听非回环地址（实例对局域网/公网开放）、
     * 或认证未启用（无门槛即可调用管理接口）。两者都不成立时视为本机开发。</p>
     */
    public static boolean resolveStrict(Mode mode, String bindHost, boolean authEnabled) {
        return switch (mode) {
            case STRICT -> true;
            case OFF -> false;
            case AUTO -> !isLoopbackHost(bindHost) || !authEnabled;
        };
    }

    /** 主机是否为回环/本机地址。 */
    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return true; // 未显式配置时按默认（127.0.0.1）处理
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(h) || "127.0.0.1".equals(h)
                || "::1".equals(h) || "[::1]".equals(h);
    }

    /**
     * 检查危险环境变量注入。始终执行，与严格模式无关。
     *
     * @return null 表示通过，否则返回拒绝原因
     */
    public static String checkEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        Set<String> hits = new TreeSet<>();
        for (String key : env.keySet()) {
            if (key == null) {
                continue;
            }
            if (BLOCKED_ENV_VARS.contains(key.trim().toLowerCase(Locale.ROOT))) {
                hits.add(key);
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        return "禁止注入危险环境变量: " + String.join(", ", hits);
    }

    /**
     * 执行完整策略判定。
     *
     * @param name          服务器名（仅用于日志/审计）
     * @param command       可执行文件或路径
     * @param args          启动参数（当前仅记录，不参与判定）
     * @param env           额外环境变量
     * @param strict        是否启用可执行文件白名单
     * @param allowedExtra  配置追加的可执行文件名
     * @param allowedDirs   配置追加的可执行文件目录
     */
    public static Decision evaluate(String name, String command, List<String> args,
                                    Map<String, String> env, boolean strict,
                                    Set<String> allowedExtra, Set<String> allowedDirs) {
        if (command == null || command.isBlank()) {
            return Decision.deny("stdio MCP 服务器必须配置 command");
        }

        String envProblem = checkEnv(env);
        if (envProblem != null) {
            return Decision.deny(envProblem);
        }

        if (!strict) {
            return Decision.allow();
        }

        String baseName = baseNameOf(command);
        Set<String> allowedNames = new TreeSet<>(DEFAULT_ALLOWED_COMMANDS);
        if (allowedExtra != null) {
            for (String extra : allowedExtra) {
                if (extra != null && !extra.isBlank()) {
                    allowedNames.add(extra.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (!allowedNames.contains(baseName.toLowerCase(Locale.ROOT))) {
            return Decision.deny("可执行文件不在白名单内: " + baseName
                    + "（当前为严格模式：非回环监听或认证未启用）");
        }

        // 含路径分隔符时，额外要求所在目录在允许目录内，避免 /tmp/evil/node 这类伪装
        if (containsSeparator(command)) {
            Path resolved = resolvePath(command);
            if (resolved == null) {
                return Decision.deny("无法解析可执行文件路径: " + command);
            }
            Path dir = resolved.getParent();
            Set<String> dirs = new TreeSet<>(DEFAULT_ALLOWED_DIRS);
            if (allowedDirs != null) {
                for (String extra : allowedDirs) {
                    if (extra != null && !extra.isBlank()) {
                        dirs.add(canonicalDir(Paths.get(extra.trim())));
                    }
                }
            }
            if (dir == null || !dirs.contains(canonicalDir(dir))) {
                return Decision.deny("可执行文件所在目录不在白名单内: "
                        + (dir == null ? command : dir.toString()));
            }
        }

        return Decision.allow();
    }

    private static boolean containsSeparator(String command) {
        return command.indexOf('/') >= 0 || command.indexOf('\\') >= 0;
    }

    private static String baseNameOf(String command) {
        String normalized = command.replace('\\', '/');
        int idx = normalized.lastIndexOf('/');
        return idx >= 0 ? normalized.substring(idx + 1) : normalized;
    }

    /**
     * 目录的规范形式。
     *
     * <p>必须与 {@link #resolvePath} 保持同一套规范化口径，否则在 macOS 这类
     * {@code /var -> /private/var} 存在符号链接的系统上，配置里的目录与解析出的
     * 可执行文件目录会字符串不等，导致白名单误拒。</p>
     */
    private static String canonicalDir(Path dir) {
        try {
            Path absolute = dir.isAbsolute() ? dir : dir.toAbsolutePath();
            absolute = absolute.normalize();
            return Files.exists(absolute) ? absolute.toRealPath().toString() : absolute.toString();
        } catch (Exception e) {
            return dir.toString();
        }
    }

    /** 解析为规范绝对路径；解析失败返回 null。 */
    private static Path resolvePath(String command) {
        try {
            Path path = Paths.get(command);
            if (!path.isAbsolute()) {
                path = path.toAbsolutePath();
            }
            path = path.normalize();
            if (Files.exists(path)) {
                return path.toRealPath();
            }
            return path;
        } catch (Exception e) {
            return null;
        }
    }
}
