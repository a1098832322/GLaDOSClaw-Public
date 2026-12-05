package com.zl.ai.gladosclaw.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.share.ShareBundle;
import com.zl.ai.gladosclaw.share.ShareCipher;
import com.zl.ai.gladosclaw.share.ShareExporter;
import com.zl.ai.gladosclaw.share.ShareImporter;
import com.zl.ai.gladosclaw.share.ShareInspector;
import com.zl.ai.gladosclaw.share.ShareSelection;
import com.zl.ai.gladosclaw.share.ShareValidation;

import java.io.Console;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

/**
 * {@code glados share}：不依赖 gateway 的离线导出 / 预览 / 导入 / 解密（设计 §9）。
 *
 * <p>口令只从 TTY 或 stdin 读取，<b>永不提供 {@code --password}</b>——命令行参数会进入
 * shell history 与 {@code ps}，等于把口令公开。</p>
 */
public class ShareCommand extends CliCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String name() {
        return "share";
    }

    @Override
    public String description() {
        return "配置加密分享（导出/预览/导入/解密，无需 gateway 运行）";
    }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printHelp();
            return args.length == 0 ? 1 : 0;
        }
        String action = args[0];
        Map<String, String> options = parseArgs(args, 1);
        try {
            return switch (action) {
                case "export" -> export(options);
                case "inspect" -> inspect(options, args);
                case "import" -> importShare(options, args);
                case "decrypt" -> decrypt(options, args);
                default -> {
                    printHelp();
                    yield 1;
                }
            };
        } catch (ShareValidation.ShareException e) {
            System.err.println("[" + e.code() + "] " + e.getMessage());
            return 2;
        }
    }

    @Override
    public void printHelp() {
        System.out.println("用法:");
        System.out.println("  glados share export  --provider openai[,anthropic] [--model gpt-5]");
        System.out.println("                       [--kb store,embedding] [--no-secrets] [--label \"…\"]");
        System.out.println("                       [--out x.gladoss] [--stdout]");
        System.out.println("  glados share inspect <file> [--password-stdin]");
        System.out.println("  glados share import  <file> [--password-stdin] [--dry-run] [--yes]");
        System.out.println("  glados share decrypt <file> [--password-stdin] [--out plain.json --force]");
        System.out.println();
        System.out.println("口令默认从终端交互读取；--password-stdin 用于管道。");
        System.out.println("decrypt 默认只打印脱敏摘要；--out 写明文时必须同时给 --force。");
    }

    // ==================== export ====================

    private int export(Map<String, String> options) throws IOException {
        Config config = loadConfig();
        if (config == null) return 1;

        List<String> providers = splitList(options.get("provider"));
        List<String> models = splitList(options.get("model"));
        List<String> knowledgeBase = splitList(options.get("kb"));
        boolean includesSecrets = !options.containsKey("no-secrets");
        String label = options.get("label");

        if (providers.isEmpty() && models.isEmpty() && knowledgeBase.isEmpty()) {
            System.err.println("请至少选择一个分享项：--provider / --model / --kb");
            return 1;
        }

        char[] password = readPassword(options, false);
        if (password == null) return 1;
        try {
            ShareValidation.checkCustomPassword(password);
            ShareExporter exporter = new ShareExporter(MAPPER);
            ShareSelection selection = new ShareSelection(
                    providers, models, knowledgeBase, includesSecrets, label);
            ObjectNode bundle = exporter.buildBundle(config, selection, VERSION);
            ShareCipher.Encrypted encrypted = new ShareCipher()
                    .encrypt(MAPPER.writeValueAsString(bundle), password);
            String text = MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(encrypted.envelope());

            String out = options.get("out");
            if (options.containsKey("stdout")) {
                System.out.println(text);
            } else {
                Path target = Path.of(out == null || out.isBlank()
                        ? ShareExporter.defaultFilename() : out);
                Files.writeString(target, text, StandardCharsets.UTF_8);
                System.out.println("已写入: " + target.toAbsolutePath());
            }

            for (String warning : exporter.warnings(config, selection, bundle)) {
                System.out.println("注意: " + warning);
            }
            if (encrypted.passwordGenerated()) {
                System.out.println();
                System.out.println("一次性口令（只显示这一次，请与文件分开传递）:");
                System.out.println("  " + ShareCipher.formatPassword(encrypted.password()));
            }
            return 0;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // ==================== inspect ====================

    private int inspect(Map<String, String> options, String[] args) throws IOException {
        String file = positional(args, 1);
        if (file == null) {
            System.err.println("缺少分享文件路径");
            return 1;
        }
        Config config = loadConfig();
        if (config == null) return 1;
        char[] password = readPassword(options, true);
        if (password == null) return 1;
        try {
            ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
            ShareBundle bundle = inspector.open(Files.readString(Path.of(file)), password);
            ObjectNode preview = inspector.inspect(config, bundle);
            printPreview(preview);
            return 0;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // ==================== import ====================

    private int importShare(Map<String, String> options, String[] args) throws IOException {
        String file = positional(args, 1);
        if (file == null) {
            System.err.println("缺少分享文件路径");
            return 1;
        }
        Config config = loadConfig();
        if (config == null) return 1;

        char[] password = readPassword(options, true);
        if (password == null) return 1;
        try {
            String text = Files.readString(Path.of(file));
            ShareInspector inspector = new ShareInspector(MAPPER, new ShareCipher());
            ShareBundle bundle = inspector.open(text, password);
            ObjectNode preview = inspector.inspect(config, bundle);
            printPreview(preview);

            if (options.containsKey("dry-run")) {
                System.out.println("\n[dry-run] 未修改任何配置。");
                return 0;
            }
            if (!options.containsKey("yes") && !confirm()) {
                System.out.println("已取消，未修改任何配置。");
                return 1;
            }

            // CLI 没有前端逐项选择冲突策略：与 REST 默认一致，冲突项全部 skip
            ShareImporter.Result result = new ShareImporter(MAPPER)
                    .apply(config, getConfigPath(), bundle, Map.of());
            System.out.println();
            System.out.println("导入完成:");
            printResult(result);
            return 0;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // ==================== decrypt ====================

    private int decrypt(Map<String, String> options, String[] args) throws IOException {
        String file = positional(args, 1);
        if (file == null) {
            System.err.println("缺少分享文件路径");
            return 1;
        }
        char[] password = readPassword(options, true);
        if (password == null) return 1;
        try {
            ShareCipher cipher = new ShareCipher();
            com.zl.ai.gladosclaw.share.ShareEnvelope.Envelope envelope =
                    cipher.parseEnvelope(Files.readString(Path.of(file)));
            String plaintext = cipher.decrypt(envelope, password);
            ShareBundle bundle = ShareBundle.parse(plaintext, MAPPER);

            System.out.println("分享内容摘要:");
            System.out.println("  创建时间: " + (bundle.createdAt() == null ? "未知" : bundle.createdAt()));
            System.out.println("  标签: " + (bundle.label() == null ? "无" : bundle.label()));
            System.out.println("  包含密钥: " + (bundle.includesSecrets() ? "是" : "否"));
            if (!bundle.providerNames().isEmpty()) {
                System.out.println("  提供商: " + String.join(", ", bundle.providerNames()));
            }
            if (!bundle.models().isEmpty()) {
                List<String> ids = new ArrayList<>();
                bundle.models().forEach(m -> ids.add(m.path("id").asText()));
                System.out.println("  模型: " + String.join(", ", ids));
            }
            if (bundle.store() != null) {
                System.out.println("  向量库: " + bundle.store().path("type").asText("")
                        + " " + bundle.store().path("url").asText(""));
            }
            if (bundle.embedding() != null) {
                System.out.println("  Embedding: " + bundle.embedding().path("model").asText("")
                        + "（维度 " + bundle.embedding().path("dimension").asInt(0) + "）");
            }

            String out = options.get("out");
            if (out == null || out.isBlank()) {
                return 0;
            }
            if (!options.containsKey("force")) {
                System.err.println("写明文需要显式 --force");
                return 1;
            }
            Path target = Path.of(out);
            Files.writeString(target, plaintext, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(target,
                        PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 文件系统（Windows）：权限由 ACL 继承，跳过
            }
            System.out.println("明文已写入: " + target.toAbsolutePath() + "（请用后删除）");
            return 0;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    // ==================== 输入与输出 ====================

    /**
     * 读取口令：{@code --password-stdin} 读一行 stdin；否则走 TTY。
     *
     * @param required false 时 TTY 下允许直接回车 → 生成随机口令
     */
    private char[] readPassword(Map<String, String> options, boolean required) {
        if (options.containsKey("password-stdin")) {
            Scanner scanner = new Scanner(System.in, StandardCharsets.UTF_8);
            String line = scanner.hasNextLine() ? scanner.nextLine() : "";
            return line.toCharArray();
        }
        Console console = System.console();
        if (console == null) {
            System.err.println("当前环境没有可交互终端，请使用 --password-stdin 从管道读取口令");
            return null;
        }
        char[] password = console.readPassword(required ? "口令: " : "口令（直接回车自动生成）: ");
        if (password == null) {
            System.err.println("未读取到口令");
            return null;
        }
        return password;
    }

    private boolean confirm() {
        Console console = System.console();
        if (console == null) {
            System.err.println("当前环境没有可交互终端；确认导入请加 --yes");
            return false;
        }
        String answer = console.readLine("将按预览结果写入配置，继续？[y/N] ");
        return answer != null && (answer.equalsIgnoreCase("y") || answer.equalsIgnoreCase("yes"));
    }

    private void printPreview(JsonNode preview) {
        System.out.println("分享预览" + (preview.path("label").isMissingNode()
                ? "" : "：" + preview.path("label").asText("")));
        System.out.println("  包含密钥: " + preview.path("includesSecrets").asBoolean(false));
        for (JsonNode provider : preview.path("providers")) {
            System.out.println("  [provider] " + provider.path("name").asText()
                    + "  " + provider.path("status").asText()
                    + "  key=" + provider.path("apiKeyMasked").asText("")
                    + "  models=" + provider.path("modelCount").asInt(0));
        }
        for (JsonNode model : preview.path("models")) {
            System.out.println("  [model] " + model.path("id").asText()
                    + "  " + model.path("status").asText());
        }
        JsonNode kb = preview.path("knowledgeBase");
        if (kb.has("store")) {
            System.out.println("  [kb.store] " + kb.path("store").path("status").asText()
                    + "  " + kb.path("store").path("url").asText(""));
        }
        if (kb.has("embedding")) {
            System.out.println("  [kb.embedding] " + kb.path("embedding").path("status").asText()
                    + "  " + kb.path("embedding").path("model").asText(""));
        }
        for (JsonNode warning : preview.path("warnings")) {
            System.out.println("  注意: " + warning.asText());
        }
    }

    private void printResult(ShareImporter.Result result) {
        System.out.println("  提供商: 新增 " + result.providersAdded()
                + "，覆盖 " + result.providersUpdated()
                + "，跳过 " + result.providersSkipped());
        System.out.println("  模型:   新增 " + result.modelsAdded()
                + "，覆盖 " + result.modelsUpdated()
                + "，跳过 " + result.modelsSkipped());
        System.out.println("  知识库: 向量库 " + (result.storeApplied() ? "已应用" : "未改")
                + "，Embedding " + (result.embeddingApplied() ? "已应用" : "未改"));
        for (String note : result.notes()) {
            System.out.println("  提示: " + note);
        }
    }

    private static List<String> splitList(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) return result;
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) result.add(trimmed);
        }
        return result;
    }

    /** 取第一个非 option 的参数（文件路径）。 */
    private static String positional(String[] args, int start) {
        for (int i = start; i < args.length; i++) {
            if (!args[i].startsWith("-")) return args[i];
        }
        return null;
    }
}
