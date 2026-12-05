package com.zl.ai.gladosclaw.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 测试用 home 沙箱：让整个测试 JVM 的 {@code user.home} 指向临时目录，
 * 从根上杜绝测试读到或覆盖开发者真实的 {@code ~/.glados/config.json}。
 *
 * <p>背景（真实事故）：建用户等成功路径会经
 * {@code WebUtils.saveConfig} → {@code ConfigLoader.getConfigPath()} 直接写
 * {@code $user.home/.glados/config.json}。只要某个用例忘了隔离 {@code user.home}，
 * 一次全量测试就会把开发者真实配置（providers/models/team）覆盖成测试夹具。</p>
 *
 * <p>本类由 {@link IsolatedHomeExtension} 通过 JUnit 5 的 {@code Extension}
 * ServiceLoader 在<b>所有</b>测试类上自动生效，不依赖用例作者是否知道这条规则。</p>
 *
 * <p>沙箱内容：真实 {@code ~/.glados/config.json} 的副本，但所有密钥字段
 * （{@code apiKey} / {@code secret} / {@code token} / {@code password} /
 * {@code credential}）一律置空。结构保持真实，测试进程内不存在任何可用凭据，
 * 既避免误发真实付费请求，也避免密钥被写进日志或失败快照。</p>
 */
public final class HomeSandbox {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 键名命中即视为凭据：值被置空，子节点仍继续脱敏。 */
    private static final Pattern SENSITIVE_KEY =
            Pattern.compile("(?i)(apikey|api_key|secret|token|password|credential)");

    private static final String CONFIG_DIR = ".glados";
    private static final String CONFIG_FILE = "config.json";

    /**
     * 真实 home 从环境变量解析，而不是 {@code user.home} 系统属性——
     * 后者可能已被其它代码改写，用它会让沙箱"自我复制"到错误位置。
     */
    private static final Path REAL_HOME = resolveRealHome();

    private static volatile Path sandboxHome;
    private static volatile boolean installed;

    private HomeSandbox() {
    }

    /** 运行测试的机器上真实的 home 目录。 */
    public static Path realHome() {
        return REAL_HOME;
    }

    /**
     * 幂等地安装沙箱并返回沙箱 home。首次调用后 {@code user.home} 始终指向该目录。
     */
    public static synchronized Path ensure() {
        if (installed) return sandboxHome;

        Path root = Paths.get(System.getProperty("user.dir"), "target", "test-home",
                "home-" + Long.toHexString(System.nanoTime()));
        try {
            Files.createDirectories(root.resolve(CONFIG_DIR));
            writeScrubbedConfig(root);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "无法准备隔离的测试 home 目录：" + root, e);
        }

        sandboxHome = root;
        System.setProperty("user.home", root.toString());
        Runtime.getRuntime().addShutdownHook(
                new Thread(() -> deleteRecursively(root), "glados-test-home-cleanup"));
        installed = true;
        return root;
    }

    /**
     * 当前沙箱根目录；未安装时抛错而不是静默返回 {@code null}，
     * 以免调用方以为自己拿到了隔离路径。
     */
    public static Path root() {
        Path current = sandboxHome;
        if (current == null) {
            throw new IllegalStateException("HomeSandbox.ensure() 尚未执行，测试未处于 home 沙箱内");
        }
        return current;
    }

    /** 沙箱里的 {@code config.json} 路径（可能不存在）。 */
    public static Path sandboxConfigPath() {
        return root().resolve(CONFIG_DIR).resolve(CONFIG_FILE);
    }

    private static Path resolveRealHome() {
        String env = System.getenv("HOME");
        if (env == null || env.isBlank()) env = System.getenv("USERPROFILE");
        if (env == null || env.isBlank()) env = System.getProperty("user.home");
        return Paths.get(env).toAbsolutePath().normalize();
    }

    /**
     * 复制真实配置到沙箱并脱敏。真实配置不存在时保持沙箱为空目录——
     * 此时测试仍与今天"临时空目录"下的行为一致。
     */
    private static void writeScrubbedConfig(Path root) throws IOException {
        Path source = REAL_HOME.resolve(CONFIG_DIR).resolve(CONFIG_FILE);
        if (!Files.isRegularFile(source)) return;

        JsonNode tree = MAPPER.readTree(Files.readString(source));
        scrub(tree);
        Files.writeString(root.resolve(CONFIG_DIR).resolve(CONFIG_FILE),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(tree));
    }

    /** 递归置空凭据值；用 JsonNode 透传未知字段，副本结构与真实配置文件同构。 */
    private static void scrub(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode child = object.get(name);
                if (SENSITIVE_KEY.matcher(name).find()) {
                    if (child.isTextual() && !child.asText().isEmpty()) {
                        object.put(name, "");
                    } else {
                        // 键名带凭据语义却是对象/数组时，继续往下脱敏
                        scrub(child);
                    }
                } else {
                    scrub(child);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(HomeSandbox::scrub);
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理是尽力而为，失败不影响测试结论
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }
}
