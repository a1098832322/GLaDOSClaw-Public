package com.zl.ai.gladosclaw.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.capability.CapabilityPackLoader;
import com.zl.ai.gladosclaw.capability.PackValidator;
import com.zl.ai.gladosclaw.capability.ThinkingPreferenceResolver;
import com.zl.ai.gladosclaw.session.SessionManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Deterministic pack generation gates; this command never invokes an LLM. */
public class PacksCommand extends CliCommand {
    @Override public String name() { return "packs"; }
    @Override public String description() { return "校验、检查和构建能力包"; }

    @Override public int execute(String[] args) throws Exception {
        if (args.length == 0) {
            System.out.println("Usage: glados packs validate|lint|build <path> [--write-hashes] [--json]");
            return 1;
        }
        String command = args[0];
        if (!List.of("validate", "lint", "build").contains(command)) {
            System.err.println("未知 packs 子命令：" + command);
            return 1;
        }
        Path root = args.length > 1 ? Path.of(args[1]).toAbsolutePath().normalize() : null;
        if (root == null) {
            System.err.println("请指定能力包目录");
            return 1;
        }
        boolean writeHashes = List.of(args).contains("--write-hashes");
        boolean json = List.of(args).contains("--json");
        List<String> errors = new ArrayList<>();
        if (writeHashes || "build".equals(command)) {
            errors.addAll(updateBlueprintHash(root, writeHashes));
        }
        var report = new PackValidator().validate(root);
        errors.addAll(report.errors());
        errors.addAll(evaluateTriggers(root));
        if (json) {
            ObjectNode result = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
            result.put("valid", errors.isEmpty());
            result.set("errors", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(errors));
            result.set("warnings", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(report.warnings()));
            result.put("path", root.toString());
            System.out.println(com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writeValueAsString(result));
        } else {
            errors.forEach(error -> System.err.println("✗ " + error));
            report.warnings().forEach(warning -> System.out.println("! " + warning));
            if (errors.isEmpty()) System.out.println("✓ " + root + " 能力包校验通过");
        }
        return errors.isEmpty() ? 0 : 1;
    }

    /** build checks source/product consistency; --write-hashes is the explicit regeneration step. */
    static List<String> updateBlueprintHash(Path root, boolean write) throws Exception {
        Path blueprint = root.resolve("blueprint.md");
        Path manifest = root.resolve("pack.json");
        if (!Files.isRegularFile(blueprint) || !Files.isRegularFile(manifest)) return List.of();
        String expected = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(blueprint)));
        JsonNode json = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(Files.readString(manifest));
        String actual = json.path("generator").path("blueprintHash").asText("");
        if (expected.equals(actual)) return List.of();
        if (!write) return List.of("pack.json.generator.blueprintHash: 与 blueprint.md 不一致，需要重建/更新哈希");
        ((ObjectNode) json.path("generator")).put("blueprintHash", expected);
        com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writerWithDefaultPrettyPrinter()
                .writeValue(manifest.toFile(), json);
        return List.of();
    }

    /** Runs positive/negative recommendation fixtures locally, with no model calls. */
    static List<String> evaluateTriggers(Path root) throws IOException {
        Path eval = root.resolve("evals/triggers.jsonl");
        if (!Files.isRegularFile(eval)) return List.of("evals/triggers.jsonl: 缺少推荐评测集");
        JsonNode manifest = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(
                Files.readString(root.resolve("pack.json")));
        String id = manifest.path("id").asText("");
        int positives = 0, positiveHits = 0, negatives = 0, falsePositives = 0;
        List<String> errors = new ArrayList<>();
        for (String line : Files.readAllLines(eval, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode test = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(line);
            boolean expected = false;
            for (JsonNode value : test.path("expected")) if (id.equals(value.asText())) expected = true;
            boolean actual = score(manifest, test.path("text").asText("")) >= manifest.path("triggers").path("minScore").asInt(2);
            if (expected) { positives++; if (actual) positiveHits++; }
            else { negatives++; if (actual) falsePositives++; }
        }
        if (positives == 0 || (double) positiveHits / positives < 0.9) {
            errors.add("evals/triggers.jsonl: 正例命中率低于 90%（" + positiveHits + "/" + positives + "）");
        }
        if (negatives == 0 || (double) falsePositives / negatives > 0.05) {
            errors.add("evals/triggers.jsonl: 反例误报高于 5%（" + falsePositives + "/" + negatives + "）");
        }
        return errors;
    }

    private static int score(JsonNode manifest, String text) {
        int score = 0;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        int hits = 0;
        for (JsonNode language : manifest.path("triggers").path("keywords")) {
            for (JsonNode keyword : language) if (lower.contains(keyword.asText().toLowerCase(java.util.Locale.ROOT))) hits++;
        }
        score += Math.min(3, hits);
        for (JsonNode expression : manifest.path("triggers").path("patterns")) {
            if (java.util.regex.Pattern.compile(expression.asText(), java.util.regex.Pattern.CASE_INSENSITIVE
                    | java.util.regex.Pattern.UNICODE_CASE).matcher(text).find()) { score += 2; break; }
        }
        for (JsonNode negative : manifest.path("triggers").path("negative")) {
            if (lower.contains(negative.asText().toLowerCase(java.util.Locale.ROOT))) { score -= 2; break; }
        }
        return score;
    }
}
