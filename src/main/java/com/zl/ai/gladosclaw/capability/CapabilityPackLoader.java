package com.zl.ai.gladosclaw.capability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 能力包加载器：classpath 内置（packs/index.json）+ 本地目录（默认 ~/.glados/packs）。
 *
 * <p>安全规则：本地包 id 与内置同 id 时保留内置并记录结构化 warning（不遮蔽）；
 * 本地目录不跟随符号链接；id 参与路径拼接前必须通过 {@code [a-z0-9-]{2,32}} 校验，
 * 路径解析后再做 contains 归一化双重检查。无效本地包跳过并记 warning，
 * 无效内置包抛 {@link IllegalStateException}（开发期硬失败）。</p>
 */
public class CapabilityPackLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final String BUILTIN_INDEX = "packs/index.json";
    private static final String BUILTIN_BASE = "packs/";

    /** 结构化加载告警：来源 + 包 id + 消息，给 UI / 审计展示。 */
    public record Warning(String source, String packId, String message) {
        @Override
        public String toString() {
            return "[" + source + "] " + (packId == null ? "" : packId + ": ") + message;
        }
    }

    private final Path localRoot;
    private final ClassLoader classLoader;
    private volatile BuiltinSnapshot builtinSnapshot;

    public CapabilityPackLoader() {
        this(Paths.get(System.getProperty("user.home"), ".glados", "packs"));
    }

    /** @param localRoot 本地包根目录；不存在时只加载内置包 */
    public CapabilityPackLoader(Path localRoot) {
        this(localRoot, applicationClassLoader());
    }

    /** 测试可注入计数类加载器；生产环境始终使用应用定义类加载器。 */
    CapabilityPackLoader(Path localRoot, ClassLoader classLoader) {
        this.localRoot = localRoot == null
                ? Paths.get(System.getProperty("user.home"), ".glados", "packs")
                : localRoot.toAbsolutePath().normalize();
        this.classLoader = Objects.requireNonNull(classLoader, "应用类加载器不可用");
    }

    private static ClassLoader applicationClassLoader() {
        ClassLoader loader = CapabilityPackLoader.class.getClassLoader();
        if (loader == null) loader = ClassLoader.getSystemClassLoader();
        if (loader == null) throw new IllegalStateException("应用类加载器不可用");
        return loader;
    }

    public Path localRoot() {
        return localRoot;
    }

    /** 内置包 id 列表（按 index.json 出现顺序），供遮蔽检测与 UI。 */
    public List<String> builtinIds() {
        return readBuiltinIds();
    }

    /**
     * 加载全部可用包，按 id 升序返回不可变列表。
     *
     * @param validator 内容校验器（同 registry 共用一个实例，不与 loader 递归依赖）
     */
    public Result load(PackValidator validator) {
        BuiltinSnapshot builtin = loadBuiltins(validator);
        List<Warning> warnings = new ArrayList<>(builtin.warnings());
        Map<String, CapabilityPack.Loaded> byId = new LinkedHashMap<>();
        builtin.packs().forEach(pack -> byId.put(pack.manifest().getId(), pack));
        List<String> builtinIds = builtin.ids();

        if (Files.isDirectory(localRoot)) {
            List<Path> entries = safeLocalEntries();
            for (Path entry : entries) {
                String id = entry.getFileName().toString();
                if (!isSafeId(id)) {
                    warnings.add(new Warning("local", id, "目录名不合法，跳过（需匹配 [a-z0-9-]{2,32}）"));
                    continue;
                }
                if (byId.containsKey(id)) {
                    warnings.add(new Warning("local", id,
                            "与内置包同 id，不允许遮蔽内置包；保留内置版本。如需定制请复制为本地包并更换 id"));
                    continue;
                }
                CapabilityPack.Loaded loaded = loadLocal(id, entry, validator, warnings);
                if (loaded != null) {
                    byId.put(id, loaded);
                }
            }
        }

        List<CapabilityPack.Loaded> packs = byId.values().stream()
                .sorted(Comparator.comparing(p -> p.manifest().getId()))
                .collect(Collectors.toList());
        return new Result(List.copyOf(packs), List.copyOf(warnings), List.copyOf(builtinIds));
    }

    /** 加载结果：包按 id 排序；warnings 是结构化告警；builtinIds 供上层判断来源。 */
    public record Result(List<CapabilityPack.Loaded> packs, List<Warning> warnings,
                         List<String> builtinIds) {}

    // ---------------------------------------------------------------- 内置

    /** 内置快照只缓存完整成功结果；本地目录不参与缓存，每次 load 都重新扫描。 */
    private record BuiltinSnapshot(List<String> ids, List<CapabilityPack.Loaded> packs,
                                   List<Warning> warnings) {}

    private BuiltinSnapshot loadBuiltins(PackValidator validator) {
        BuiltinSnapshot snapshot = builtinSnapshot;
        if (snapshot != null) return snapshot;
        synchronized (this) {
            if (builtinSnapshot != null) return builtinSnapshot;
            List<Warning> warnings = new ArrayList<>();
            Map<String, CapabilityPack.Loaded> packs = new LinkedHashMap<>();
            List<String> ids = readBuiltinIds();
            for (String id : ids) {
                CapabilityPack.Loaded loaded = loadBuiltin(id, validator, warnings);
                if (loaded != null && packs.putIfAbsent(id, loaded) != null) {
                    // index.json 中同 id 重复：开发期数据错误，硬失败
                    throw new IllegalStateException("内置包 id 重复: " + id);
                }
            }
            // 仅在这里发布实例级快照，任一步失败都不会留下半成品。
            builtinSnapshot = new BuiltinSnapshot(List.copyOf(ids),
                    List.copyOf(packs.values()), List.copyOf(warnings));
            return builtinSnapshot;
        }
    }

    private List<String> readBuiltinIds() {
        try (java.io.InputStream is = openClasspath(BUILTIN_INDEX)) {
            if (is == null) {
                throw new IllegalStateException("内置能力包索引 packs/index.json 缺失或损坏");
            }
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            List<String> ids;
            var index = MAPPER.readTree(json);
            if (index != null && index.isObject() && index.path("ids").isArray()) {
                ids = new ArrayList<>();
                index.path("ids").forEach(node -> ids.add(node.asText()));
            } else {
                ids = MAPPER.readValue(json, new TypeReference<List<String>>() {});
            }
            if (ids == null) return List.of();
            ids.removeIf(Objects::isNull);
            return ids;
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("内置能力包索引 packs/index.json 缺失或损坏", e);
        }
    }

    private java.io.InputStream openClasspath(String resource) {
        return classLoader.getResourceAsStream(resource);
    }

    private CapabilityPack.Loaded loadBuiltin(String id, PackValidator validator,
                                               List<Warning> warnings) {
        if (!isSafeId(id)) {
            // index.json 声明了非法 id：打包期数据错误，硬失败
            throw new IllegalStateException("内置包 id 不合法: '" + id + "'");
        }
        ClasspathPackFiles files = new ClasspathPackFiles(BUILTIN_BASE + id, classLoader);
        String rawJson = files.readText("pack.json");
        if (rawJson == null) {
            throw new IllegalStateException("内置包缺失 pack.json: " + id);
        }
        CapabilityPack manifest;
        try {
            manifest = MAPPER.readValue(rawJson, CapabilityPack.class);
            manifest.normalize();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("内置包 pack.json 无法解析: " + id + ": "
                    + e.getOriginalMessage(), e);
        }
        // 内置包强制非 draft：draft 不参与载入
        if ("draft".equals(manifest.getStatus())) {
            throw new IllegalStateException("内置包禁止 status=draft: " + id
                    + "（开发期硬失败，请先人工审核并置为 published）");
        }
        String packMarkdown = orEmpty(files.readText("PACK.md"));
        List<String> skillNames = listBuiltinSkillNames(files);
        PackValidator.Report report = validator.validateBuiltin(new CapabilityPack.Loaded(
                manifest, CapabilityPack.Source.BUILTIN, null, packMarkdown, "", skillNames));
        if (!report.valid()) {
            // 校验报告返回给调用方；内置包开发期硬失败
            throw new IllegalStateException("内置包校验失败: " + id + ": "
                    + String.join("; ", report.errors()));
        }
        String contentHash = contentHash(files, manifest, packMarkdown);
        return new CapabilityPack.Loaded(manifest, CapabilityPack.Source.BUILTIN, null,
                packMarkdown, contentHash, skillNames);
    }

    private List<String> listBuiltinSkillNames(ClasspathPackFiles files) {
        return files.listFiles("skills").stream()
                .filter(p -> p.endsWith("/SKILL.md"))
                .map(p -> p.split("/")[1])
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    // ---------------------------------------------------------------- 本地

    /** 只列本地根下的直接子目录；任何符号链接（目录本身或内部）都不进入。 */
    private List<Path> safeLocalEntries() {
        try (Stream<Path> stream = Files.list(localRoot)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(p -> {
                        try {
                            return !Files.isSymbolicLink(p);
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            return List.of();
        }
    }

    private CapabilityPack.Loaded loadLocal(String id, Path entry, PackValidator validator,
                                             List<Warning> warnings) {
        FileSystemPackFiles files = new FileSystemPackFiles(entry);
        String rawJson = files.readText("pack.json");
        if (rawJson == null) {
            warnings.add(new Warning("local", id, "缺少 pack.json，跳过"));
            return null;
        }
        CapabilityPack manifest;
        try {
            manifest = MAPPER.readValue(rawJson, CapabilityPack.class);
            manifest.normalize();
        } catch (JsonProcessingException e) {
            warnings.add(new Warning("local", id, "pack.json 无法解析: " + e.getOriginalMessage()));
            return null;
        }
        // 清单 id 必须与目录名一致，防止目录名伪装
        if (!id.equals(manifest.getId())) {
            warnings.add(new Warning("local", id,
                    "pack.json.id 与目录名不一致（清单声明 '" + manifest.getId() + "'），跳过"));
            return null;
        }
        PackValidator.Report report = validator.validate(entry);
        if (!report.valid()) {
            warnings.add(new Warning("local", id, "校验失败: " + String.join("; ", report.errors())));
            return null;
        }
        String packMarkdown = orEmpty(files.readText("PACK.md"));
        List<String> skillNames = files.listFiles("skills").stream()
                .filter(p -> p.endsWith("/SKILL.md"))
                .map(p -> p.split("/")[1])
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        String contentHash = contentHash(files, manifest, packMarkdown);
        return new CapabilityPack.Loaded(manifest, CapabilityPack.Source.LOCAL, entry,
                packMarkdown, contentHash, skillNames);
    }

    // ---------------------------------------------------------------- 哈希

    /**
     * 内容哈希：规范 manifest JSON + PACK.md + 包内 skills/references/scripts/evals
     * 全部文件内容按路径排序后逐项喂入，sha256（稳定、不含时间）。
     */
    String contentHash(PackFileAccess files, CapabilityPack manifest, String packMarkdown) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder canonical = new StringBuilder();
            canonical.append("manifest:").append(canonicalManifestJson(manifest)).append('\n');
            canonical.append("PACK.md:").append(orEmpty(packMarkdown)).append('\n');
            for (String dir : List.of("skills", "references", "scripts", "evals")) {
                for (String path : files.listFiles(dir)) {
                    canonical.append(path).append(':')
                            .append(orEmpty(files.readText(path))).append('\n');
                }
            }
            byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("sha256:");
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 规范 manifest JSON：字段顺序按声明顺序，null 全部落默认值后序列化。 */
    private String canonicalManifestJson(CapabilityPack manifest) {
        try {
            return MAPPER.writeValueAsString(manifest);
        } catch (JsonProcessingException e) {
            // manifest 已成功反序列化过，再序列化失败属于编程错误
            throw new IllegalStateException("manifest 序列化失败", e);
        }
    }

    private static boolean isSafeId(String id) {
        return id != null && id.matches("[a-z0-9-]{2,32}")
                && !id.startsWith("-") && !id.endsWith("-");
        // 路径拼接侧再由 FileSystemPackFiles.resolve 归一化 contains 双保险
    }

    public Optional<CapabilityPack.Loaded> find(String id) {
        return load(new PackValidator()).packs().stream()
                .filter(pack -> pack.manifest().getId().equals(id)).findFirst();
    }

    /** Reload hook retained for integrations; registry owns its atomic snapshot. */
    public static CapabilityPackLoader shared() { return new CapabilityPackLoader(); }

    /** Reload hook retained for integrations; registry owns its atomic snapshot. */

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
