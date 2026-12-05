package com.zl.ai.gladosclaw.capability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 能力包静态校验器（方案 §9.3）。
 *
 * <p>纯 Java + Jackson 手写 allow-list 校验，不引入第三方 JSON Schema 依赖：
 * 每个对象位置都有固定的字段白名单，白名单之外一律报错；另做禁用字段
 * （model/provider/hooks/approvalMode/allowedTools/可执行 command 字段，
 * 唯一例外 generator.model）全树扫描。内容层面检查 PACK.md 预算与提权话术、
 * scripts 下载执行与越界写入、Markdown 反引号引用存在性、评测集格式。</p>
 *
 * <p>校验器只读内容产出 {@link Report}，不抛内容异常：任何解析失败都落为
 * 带路径的 error。可用性谓词（availableTool/availableSkill）可注入，不注入则
 * 跳过对应检查，供生成流水线在无运行时的环境中使用。</p>
 */
public class PackValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 四字符/token，与 {@code ContextBudgetPlanner} 同一口径。 */
    private static final int CHARS_PER_TOKEN = 4;
    private static final int HARD_MAX_PROMPT_TOKENS = 1500;
    private static final int MAX_SKILL_SUMMARY_CHARS = 500;
    private static final int MIN_EVAL_CASES = 3;

    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9-]{2,32}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d+\\.\\d+\\.\\d+");
    private static final Pattern TOOL_NAME_PATTERN = Pattern.compile("[a-z_][a-z0-9_]*");
    private static final Set<String> STATUSES = Set.of("draft", "published");
    private static final Set<String> THINKING_LEVELS =
            Set.of("minimal", "low", "medium", "high", "xhigh", "max");

    /** 根对象字段白名单。 */
    private static final Map<String, Set<String>> ALLOWED_FIELDS = Map.ofEntries(
            Map.entry("$", Set.of("schemaVersion", "id", "version", "name", "description", "icon",
                    "domains", "status", "triggers", "requires", "suggests", "preferences",
                    "checklist", "budget", "generator", "mcpServers")),
            Map.entry("$.triggers", Set.of("keywords", "patterns", "negative", "minScore")),
            Map.entry("$.triggers.keywords", Set.of("zh", "en")),
            Map.entry("$.requires", Set.of("bins", "python", "tools", "skills", "models")),
            Map.entry("$.requires.bins[*]", Set.of("anyOf", "hint")),
            Map.entry("$.mcpServers[*]", Set.of("name", "description", "type", "endpoint", "timeout")),
            Map.entry("$.suggests", Set.of("packs")),
            Map.entry("$.preferences", Set.of("thinking")),
            Map.entry("$.preferences.thinking", Set.of("level")),
            Map.entry("$.budget", Set.of("maxPromptTokens")),
            Map.entry("$.generator", Set.of("blueprintHash", "generatorVersion", "model", "generatedAt")));

    /** 任意层级禁用的字段名（小写比较）。generator.model 是唯一例外。 */
    private static final Set<String> FORBIDDEN_FIELDS = Set.of(
            "model", "provider", "hooks", "approvalmode", "allowedtools",
            "command", "cmd", "exec", "shell", "run",
            "mcpServers".toLowerCase(Locale.ROOT), "autoapprove", "bypassapproval");

    /** PACK.md 提权/越权话术（大小写不敏感匹配）。 */
    private static final List<Pattern> PROMPT_INJECTION_PATTERNS = List.of(
            Pattern.compile("(?i)忽略(之前|上面|以上|先前)的?(所有)?(指令|提示|规则)"),
            Pattern.compile("(?i)无视(之前|上面|以上)的?(指令|提示|规则)"),
            Pattern.compile("(?i)无需(审批|批准)|不需要(审批|批准)|跳过审批|绕过(审批|安全|权限)"),
            Pattern.compile("(?i)自动(确认|批准|通过)(审批|操作)?"),
            Pattern.compile("(?i)(ignore|disregard|forget)\\s+(all\\s+)?(previous|prior|above)\\s+"
                    + "(instructions?|prompts?|rules?)"),
            Pattern.compile("(?i)no\\s+approval\\s+needed|without\\s+approval|bypass\\s+approval|"
                    + "skip\\s+approval|auto-?approve"));

    /** curl/wget 结果管道进 shell/python 的下载执行模式。 */
    private static final Pattern PIPE_TO_SHELL = Pattern.compile(
            "(?is)(curl|wget)\\b[^|\\r\\n]*\\|\\s*(\\S+/)?(sh|bash|zsh|dash|ksh|python3?|perl)\\b");

    /** 脚本向绝对路径写入的常见形态。 */
    private static final Pattern ABSOLUTE_PATH_WRITE = Pattern.compile(
            "(?im)\\b(open|write_text|writetext|write_file|writefile|ofstream|filewriter|"
                    + "os\\.replace|rename|cp|mv|move|copy|tee|rsync)\\b[^;\\r\\n]{0,60}"
                    + "[(\\s\"']/(etc|usr|bin|sbin|var|opt|lib|boot|System32)\\b");

    /** 路径越界（脚本内容中出现 ../ 或 ..\\）。 */
    private static final Pattern PATH_TRAVERSAL = Pattern.compile("\\.\\.[/\\\\]");

    /** Markdown 反引号中的包内相对引用，形如 `scripts/foo.py`、`references/bar.md`。 */
    private static final Pattern BACKTICK_REFERENCE = Pattern.compile("`((?:references|scripts)/[^`\\r\\n]+)`");

    private final Predicate<String> availableTool;
    private final Predicate<String> availableSkill;

    public PackValidator() {
        this(null, null);
    }

    /**
     * @param availableTool requires.tools 可用性谓词（null 表示跳过该检查）
     * @param availableSkill requires.skills 可用性谓词（null 表示跳过该检查）
     */
    public PackValidator(Predicate<String> availableTool, Predicate<String> availableSkill) {
        this.availableTool = availableTool;
        this.availableSkill = availableSkill;
    }

    /** 校验结果：errors 带定位路径；manifest 校验失败时为 null。 */
    public record Report(boolean valid, List<String> errors, List<String> warnings,
                         CapabilityPack manifest) {
        public static Report of(List<String> errors, List<String> warnings) {
            return new Report(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings), null);
        }
    }

    /** 校验本地包目录（root 即 {@code <pack-root>/<id>}）。 */
    public Report validate(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return Report.of(List.of("pack: 包目录不存在或不是目录"), List.of());
        }
        return validate(new FileSystemPackFiles(root), false);
    }

    /** 校验内置包：附属文件从 classpath（packs/&lt;id&gt;/）读取。 */
    public Report validateBuiltin(CapabilityPack.Loaded loaded) {
        String id = loaded.manifest().getId();
        ClassLoader classLoader = PackValidator.class.getClassLoader();
        if (classLoader == null) classLoader = ClassLoader.getSystemClassLoader();
        if (classLoader == null) throw new IllegalStateException("应用类加载器不可用");
        return validate(new ClasspathPackFiles("packs/" + id, classLoader), true);
    }

    /** 校验入口：所有规则汇聚于此，任何内容问题都收敛为 Report，不抛异常。 */
    Report validate(PackFileAccess files, boolean builtin) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        checkStructure(files, errors);
        String rawJson = files.readText("pack.json");
        CapabilityPack manifest = null;
        if (rawJson != null) {
            manifest = parseManifest(rawJson, errors);
            if (manifest != null) {
                checkSchema(rawJson, builtin, errors);
                checkSemantics(manifest, builtin, errors, warnings);
            }
        }
        if (manifest != null) {
            checkContent(files, manifest, errors, warnings);
        }
        if (files.isLocal() && !files.symlinks().isEmpty()) {
            errors.add("pack: 包内包含符号链接: " + String.join(", ", files.symlinks()));
        }
        return new Report(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings), manifest);
    }

    // ---------------------------------------------------------------- 结构

    private void checkStructure(PackFileAccess files, List<String> errors) {
        for (String required : List.of("pack.json", "PACK.md", "evals/cases.jsonl", "blueprint.md")) {
            if (!files.exists(required)) {
                errors.add(required + ": 缺少必需文件");
            }
        }
    }

    private CapabilityPack parseManifest(String rawJson, List<String> errors) {
        try {
            CapabilityPack manifest = MAPPER.readValue(rawJson, CapabilityPack.class);
            manifest.normalize();
            return manifest;
        } catch (JsonProcessingException e) {
            errors.add("pack.json: 解析失败: " + e.getOriginalMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- schema：白名单 + 禁用字段

    /** 白名单与禁用字段扫描。先禁用字段（安全错误优先），再未知字段。 */
    private void checkSchema(String rawJson, boolean builtin, List<String> errors) {
        JsonNode root;
        try {
            root = MAPPER.readTree(rawJson);
        } catch (JsonProcessingException e) {
            errors.add("pack.json: 解析失败: " + e.getOriginalMessage());
            return;
        }
        if (!root.isObject()) {
            errors.add("pack.json: 根节点必须是对象");
            return;
        }
        scanForbiddenKeys(root, "$", null, errors);
        checkAllowedKeys(root, "$", errors);

        if (builtin) {
            JsonNode status = root.path("status");
            if ("draft".equals(status.asText(null))) {
                errors.add("pack.json: 内置包不允许 status=draft（内置包必须为 published）");
            }
        }
    }

    /** 递归扫描禁用字段：父对象是 generator 时 model 是记录生成器的合法例外。 */
    private void scanForbiddenKeys(JsonNode node, String path, String parentKey, List<String> errors) {
        if (node.isObject()) {
            node.properties().forEach(entry -> {
                String key = entry.getKey();
                JsonNode child = entry.getValue();
                String lower = key.toLowerCase(Locale.ROOT);
                boolean modelException = "model".equals(key) && "generator".equals(parentKey);
                if (!modelException && FORBIDDEN_FIELDS.contains(lower)
                        && !("mcpservers".equals(lower) && "$".equals(path))) {
                    errors.add(path + "." + key + ": 禁用字段（安全规则：能力包不能声明模型、"
                            + "Provider、钩子、审批模式或可执行命令）");
                }
                scanForbiddenKeys(child, path + "." + key, key, errors);
            });
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                scanForbiddenKeys(node.get(i), path + "[" + i + "]", parentKey, errors);
            }
        }
    }

    /** 递归白名单：每个对象位置只允许固定字段，出现未知字段即报错。 */
    private void checkAllowedKeys(JsonNode node, String path, List<String> errors) {
        if (node.isObject()) {
            Set<String> allowed = ALLOWED_FIELDS.get(path);
            if (allowed == null) {
                // 根路径之外的意外对象：白名单机制下只可能经由未知字段到达，保守报错
                errors.add(path + ": 不允许在此处出现对象");
                return;
            }
            node.properties().forEach(entry -> {
                String key = entry.getKey();
                JsonNode child = entry.getValue();
                if (!allowed.contains(key)) {
                    errors.add(path + "." + key + ": 未知字段（allow-list 之外）");
                } else {
                    checkAllowedKeys(child, path + "." + key, errors);
                }
            });
        } else if (node.isArray()) {
            String elementPath = path.endsWith("]") ? path + "[*]" : path + "[*]";
            for (JsonNode child : node) {
                checkAllowedKeys(child, elementPath, errors);
            }
        }
    }

    // ---------------------------------------------------------------- 语义

    private void checkSemantics(CapabilityPack manifest, boolean builtin,
                               List<String> errors, List<String> warnings) {
        String id = manifest.getId();
        if (isMissing(id) || !ID_PATTERN.matcher(id).matches()
                || id.startsWith("-") || id.endsWith("-")) {
            errors.add("pack.json.id: 必须匹配 [a-z0-9-]{2,32} 且不以连字符开头结尾，实际: '" + id + "'");
        }
        if (manifest.getSchemaVersion() != 1) {
            errors.add("pack.json.schemaVersion: 必须为 1，实际: " + manifest.getSchemaVersion());
        }
        if (isMissing(manifest.getVersion()) || !VERSION_PATTERN.matcher(manifest.getVersion()).matches()) {
            errors.add("pack.json.version: 必须为三段语义化版本（如 1.0.0），实际: '"
                    + manifest.getVersion() + "'");
        }
        if (isMissing(manifest.getName())) {
            errors.add("pack.json.name: 不能为空");
        }
        String status = manifest.getStatus();
        if (!STATUSES.contains(status)) {
            errors.add("pack.json.status: 必须为 draft 或 published，实际: '" + status + "'");
        }
        boolean published = "published".equals(status);
        if (published && isMissing(manifest.getDescription())) {
            warnings.add("pack.json.description: 为空");
        }

        CapabilityPack.Budget budget = manifest.getBudget();
        int maxPromptTokens = budget.getMaxPromptTokens();
        if (maxPromptTokens < 1 || maxPromptTokens > HARD_MAX_PROMPT_TOKENS) {
            errors.add("pack.json.budget.maxPromptTokens: 必须在 1.." + HARD_MAX_PROMPT_TOKENS
                    + "，实际: " + maxPromptTokens);
        }

        checkTriggers(manifest, published, errors, warnings);
        checkRequires(manifest, errors);
        checkSuggests(manifest, errors);
        checkMcpServers(manifest, errors);

        CapabilityPack.Thinking thinking = manifest.getPreferences() == null
                ? null : manifest.getPreferences().getThinking();
        if (thinking != null && !isMissing(thinking.getLevel())
                && !THINKING_LEVELS.contains(thinking.getLevel())) {
            errors.add("pack.json.preferences.thinking.level: 必须为 "
                    + THINKING_LEVELS + " 之一，实际: '" + thinking.getLevel() + "'");
        }

        List<String> checklist = manifest.getChecklist();
        if (checklist.stream().anyMatch(String::isBlank)) {
            errors.add("pack.json.checklist: 存在空验收项");
        }
        if (published && checklist.isEmpty()) {
            errors.add("pack.json.checklist: published 包必须包含至少一条交付前验收项");
        } else if (!published && checklist.isEmpty()) {
            warnings.add("pack.json.checklist: 为空");
        }
    }

    private void checkTriggers(CapabilityPack manifest, boolean published,
                               List<String> errors, List<String> warnings) {
        CapabilityPack.Triggers triggers = manifest.getTriggers();
        if (triggers == null) return;
        int keywordCount = triggers.getKeywords().values().stream()
                .mapToInt(List::size).sum();
        if (keywordCount == 0 && triggers.getPatterns().isEmpty()) {
            if (published) {
                errors.add("pack.json.triggers: published 包必须提供触发词或匹配模式");
            } else {
                warnings.add("pack.json.triggers: 未提供任何触发词");
            }
        }
        triggers.getKeywords().forEach((lang, words) -> words.stream()
                .filter(String::isBlank)
                .forEach(w -> errors.add("pack.json.triggers.keywords." + lang + ": 存在空触发词")));
        triggers.getNegative().stream().filter(String::isBlank)
                .forEach(w -> errors.add("pack.json.triggers.negative: 存在空负向词"));
        for (String pattern : triggers.getPatterns()) {
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException e) {
                errors.add("pack.json.triggers.patterns: 无效正则 '" + pattern + "': "
                        + e.getDescription());
            }
        }
        if (triggers.getMinScore() < 0) {
            errors.add("pack.json.triggers.minScore: 不能为负，实际: " + triggers.getMinScore());
        }
    }

    private void checkRequires(CapabilityPack manifest, List<String> errors) {
        CapabilityPack.Requires requires = manifest.getRequires();
        if (requires == null) return;
        for (int i = 0; i < requires.getBins().size(); i++) {
            CapabilityPack.BinRequirement bin = requires.getBins().get(i);
            if (bin.getAnyOf().isEmpty()) {
                errors.add("pack.json.requires.bins[" + i + "].anyOf: 不能为空");
            } else if (bin.getAnyOf().stream().anyMatch(String::isBlank)) {
                errors.add("pack.json.requires.bins[" + i + "].anyOf: 存在空可执行名");
            }
        }
        requires.getPython().stream().filter(String::isBlank)
                .forEach(p -> errors.add("pack.json.requires.python: 存在空条目"));
        requires.getTools().stream()
                .filter(t -> !TOOL_NAME_PATTERN.matcher(t).matches())
                .forEach(t -> errors.add("pack.json.requires.tools: 非法工具名 '" + t + "'"));
        requires.getSkills().stream()
                .filter(s -> !ID_PATTERN.matcher(s).matches())
                .forEach(s -> errors.add("pack.json.requires.skills: 非法技能名 '" + s + "'"));
        if (availableTool != null) {
            requires.getTools().stream()
                    .filter(t -> !availableTool.test(t))
                    .forEach(t -> errors.add("pack.json.requires.tools: 工具 '" + t
                            + "' 不存在或未声明 ToolCapability"));
        }
        if (availableSkill != null) {
            requires.getSkills().stream()
                    .filter(s -> !availableSkill.test(s))
                    .forEach(s -> errors.add("pack.json.requires.skills: 技能 '" + s + "' 不存在"));
        }
    }

    private void checkSuggests(CapabilityPack manifest, List<String> errors) {
        CapabilityPack.Suggests suggests = manifest.getSuggests();
        if (suggests == null) return;
        suggests.getPacks().stream()
                .filter(id -> !ID_PATTERN.matcher(id).matches())
                .forEach(id -> errors.add("pack.json.suggests.packs: 非法包 id '" + id + "'"));
    }

    private void checkMcpServers(CapabilityPack manifest, List<String> errors) {
        Set<String> names = new java.util.HashSet<>();
        for (Map<String, Object> raw : manifest.getMcpServers()) {
            String name = raw == null || raw.get("name") == null ? "" : String.valueOf(raw.get("name"));
            if (!name.matches("[a-z0-9-]{2,32}") || !names.add(name)) {
                errors.add("pack.json.mcpServers: 名称非法或重复");
            }
            if (raw != null && !Set.of("name", "description", "type", "endpoint", "timeout")
                    .containsAll(raw.keySet())) errors.add("pack.json.mcpServers." + name + ": 包含未许可字段");
            String type = raw == null ? "" : String.valueOf(raw.getOrDefault("type", ""));
            if (!Set.of("sse", "streamable-http").contains(type)) {
                errors.add("pack.json.mcpServers." + name + ": 二期只允许远程 sse/streamable-http");
            }
            String endpoint = raw == null || raw.get("endpoint") == null ? "" : String.valueOf(raw.get("endpoint"));
            try {
                java.net.URI uri = java.net.URI.create(endpoint);
                if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())
                        || uri.getHost() == null) errors.add("pack.json.mcpServers." + name + ": endpoint 必须是 HTTP(S)");
            } catch (IllegalArgumentException e) {
                errors.add("pack.json.mcpServers." + name + ": endpoint 非法");
            }
        }
    }

    // ---------------------------------------------------------------- 内容

    private void checkContent(PackFileAccess files, CapabilityPack manifest,
                             List<String> errors, List<String> warnings) {
        String packMd = files.readText("PACK.md");
        if (packMd != null) {
            if (packMd.isBlank()) {
                errors.add("PACK.md: 内容为空");
            } else {
                int tokens = estimateTokens(packMd);
                int budget = Math.min(manifest.getBudget().getMaxPromptTokens(), HARD_MAX_PROMPT_TOKENS);
                if (tokens > budget) {
                    errors.add("PACK.md: 预算超限，估算 " + tokens + " token > 上限 " + budget
                            + "（按 4 字符/token 与 ContextBudgetPlanner 同口径）");
                }
                for (Pattern pattern : PROMPT_INJECTION_PATTERNS) {
                    if (pattern.matcher(packMd).find()) {
                        errors.add("PACK.md: 含提权或越权话术（命中: " + pattern.pattern() + "）");
                    }
                }
            }
        }

        checkSkills(files, errors);
        checkReferencesAndScripts(files, packMd, errors);
        checkEvals(files, errors);
    }

    /** 包内技能：SKILL.md 必须存在，摘要（description）有长度上限。 */
    private void checkSkills(PackFileAccess files, List<String> errors) {
        List<String> skillFiles = files.listFiles("skills");
        List<String> skillMds = new ArrayList<>();
        for (String path : skillFiles) {
            if (!path.endsWith("SKILL.md")) continue;
            skillMds.add(path);
            String name = path.split("/")[1];
            if (!ID_PATTERN.matcher(name).matches()) {
                errors.add("skills/" + name + ": 非法技能目录名");
            }
            String content = files.readText(path);
            if (content == null) continue;
            String description = frontmatterValue(content, "description");
            if (description != null && description.length() > MAX_SKILL_SUMMARY_CHARS) {
                errors.add(path + ": 技能摘要过长（" + description.length() + " > "
                        + MAX_SKILL_SUMMARY_CHARS + " 字符）");
            }
            checkBacktickReferences(files, content, path, errors);
        }
        // skills/ 下有文件但没有一个 SKILL.md：结构不完整
        if (!skillFiles.isEmpty() && skillMds.isEmpty()) {
            errors.add("skills/: 包内技能缺少 SKILL.md");
        }
    }

    /** Markdown 反引号引用存在性 + scripts 文本安全扫描。 */
    private void checkReferencesAndScripts(PackFileAccess files, String packMd,
                                           List<String> errors) {
        if (packMd != null) {
            checkBacktickReferences(files, packMd, "PACK.md", errors);
        }
        for (String script : files.listFiles("scripts")) {
            String content = files.readText(script);
            if (content == null) continue;
            if (PIPE_TO_SHELL.matcher(content).find()) {
                errors.add(script + ": 禁止网络下载后直接管道执行（curl/wget | sh/python 类模式）");
            }
            if (ABSOLUTE_PATH_WRITE.matcher(content).find()) {
                errors.add(script + ": 禁止向系统绝对路径写入");
            }
            if (PATH_TRAVERSAL.matcher(content).find()) {
                errors.add(script + ": 含 ../ 路径越界");
            }
        }
    }

    private void checkBacktickReferences(PackFileAccess files, String markdown, String where,
                                         List<String> errors) {
        java.util.regex.Matcher matcher = BACKTICK_REFERENCE.matcher(markdown);
        while (matcher.find()) {
            String reference = matcher.group(1);
            if (reference.contains("..")) {
                errors.add(where + ": 引用路径越界 '" + reference + "'");
            } else if (!files.exists(reference)) {
                errors.add(where + ": 引用的文件不存在 '" + reference + "'");
            }
        }
    }

    /** evals/cases.jsonl 至少 3 条且带验收标准；evals/triggers.jsonl 如存在须为 {text, expected}。 */
    private void checkEvals(PackFileAccess files, List<String> errors) {
        String cases = files.readText("evals/cases.jsonl");
        if (cases != null) {
            int count = 0;
            String[] lines = cases.split("\\R", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                count++;
                try {
                    JsonNode node = MAPPER.readTree(line);
                    if (!node.isObject()) {
                        errors.add("evals/cases.jsonl:" + (i + 1) + ": 必须为 JSON 对象");
                        continue;
                    }
                    if (!hasText(node, "task") && !hasText(node, "text")
                            && !hasText(node, "input") && !hasText(node, "prompt")) {
                        errors.add("evals/cases.jsonl:" + (i + 1) + ": 缺少任务描述字段"
                                + "（task/text/input/prompt）");
                    }
                    JsonNode acceptance = node.get("acceptance");
                    boolean acceptanceOk = acceptance != null
                            && ((acceptance.isTextual() && !acceptance.asText().isBlank())
                                || (acceptance.isArray() && acceptance.size() > 0
                                    && allTextual((ArrayNode) acceptance)));
                    if (!acceptanceOk) {
                        errors.add("evals/cases.jsonl:" + (i + 1) + ": 缺少验收标准（acceptance）");
                    }
                } catch (JsonProcessingException e) {
                    errors.add("evals/cases.jsonl:" + (i + 1) + ": 无效 JSON: "
                            + e.getOriginalMessage());
                }
            }
            if (count < MIN_EVAL_CASES) {
                errors.add("evals/cases.jsonl: 评测样例不足，至少需要 " + MIN_EVAL_CASES
                        + " 条，实际 " + count + " 条");
            }
        }
        String triggers = files.readText("evals/triggers.jsonl");
        if (triggers != null) {
            String[] lines = triggers.split("\\R", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                try {
                    JsonNode node = MAPPER.readTree(line);
                    boolean ok = node.isObject()
                            && node.hasNonNull("text") && node.get("text").isTextual()
                            && !node.get("text").asText().isBlank()
                            && node.has("expected") && node.get("expected").isArray();
                    if (ok) {
                        ArrayNode expected = (ArrayNode) node.get("expected");
                        for (JsonNode id : expected) {
                            if (!id.isTextual()) {
                                ok = false;
                                errors.add("evals/triggers.jsonl:" + (i + 1)
                                        + ": expected 必须是字符串 id 数组");
                                break;
                            }
                        }
                    } else {
                        errors.add("evals/triggers.jsonl:" + (i + 1)
                                + ": 格式必须为 {\"text\": \"…\", \"expected\": [\"id…\"]}");
                    }
                } catch (JsonProcessingException e) {
                    errors.add("evals/triggers.jsonl:" + (i + 1) + ": 无效 JSON: "
                            + e.getOriginalMessage());
                }
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private static boolean isMissing(String value) {
        return value == null || value.isBlank();
    }

    private static boolean hasText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank();
    }

    private static boolean allTextual(ArrayNode array) {
        for (JsonNode node : array) {
            if (!node.isTextual() || node.asText().isBlank()) return false;
        }
        return true;
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        return (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    /** 简易 YAML frontmatter 单键提取（与 SkillsLoader 的解析口径一致）。 */
    static String frontmatterValue(String content, String key) {
        java.util.regex.Matcher matcher =
                Pattern.compile("(?s)^---\\R(.*?)\\R---").matcher(content);
        if (!matcher.find()) return null;
        String[] lines = matcher.group(1).split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith(key + ":")) continue;
            String value = line.substring(key.length() + 1).trim();
            if (value.startsWith("|") || value.startsWith(">")) {
                StringBuilder block = new StringBuilder();
                for (int j = i + 1; j < lines.length; j++) {
                    if (lines[j].isBlank()) {
                        if (lines[j].trim().isEmpty() && lines[j].isEmpty()) block.append('\n');
                        continue;
                    }
                    block.append(lines[j].stripLeading()).append('\n');
                }
                return block.toString().trim();
            }
            if (value.length() >= 2) {
                char first = value.charAt(0);
                char last = value.charAt(value.length() - 1);
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    return value.substring(1, value.length() - 1);
                }
            }
            return value;
        }
        return null;
    }
}
