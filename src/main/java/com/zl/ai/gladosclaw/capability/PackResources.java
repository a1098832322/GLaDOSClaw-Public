package com.zl.ai.gladosclaw.capability;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** Extraction and read-only metadata for builtin packs. */
final class PackResources {
    private PackResources() {}

    static void copy(CapabilityPack.Loaded pack, Path target) {
        try {
            Files.createDirectories(target);
            if (pack.root() != null) {
                try (var paths = Files.walk(pack.root())) {
                    for (Path source : paths.filter(Files::isRegularFile).toList()) {
                        if (Files.isSymbolicLink(source)) continue;
                        Path relative = pack.root().relativize(source);
                        Path destination = target.resolve(relative).normalize();
                        if (!destination.startsWith(target)) throw new IOException("能力包路径越界");
                        Files.createDirectories(destination.getParent());
                        Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                return;
            }
            String base = "packs/" + pack.manifest().getId() + "/";
            List<String> files = new ArrayList<>(List.of("pack.json", "PACK.md", "blueprint.md"));
            for (String directory : List.of("skills", "references", "scripts", "evals")) {
                files.addAll(new ClasspathPackFiles(base, classLoader()).listFiles(directory));
            }
            for (String relative : files) {
                if (relative.startsWith("/") || relative.contains("..")) throw new IOException("非法包资源路径");
                try (InputStream stream = classLoader().getResourceAsStream(base + relative)) {
                    if (stream == null) continue;
                    Path destination = target.resolve(relative).normalize();
                    if (!destination.startsWith(target)) throw new IOException("能力包路径越界");
                    Files.createDirectories(destination.getParent());
                    Files.copy(stream, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("内置能力包解压失败：" + pack.manifest().getId(), e);
        }
    }

    static String skillDescription(CapabilityPack.Loaded pack, String skillName) {
        String text;
        if (pack.root() != null) {
            Path root = pack.root().resolve("skills").toAbsolutePath().normalize();
            Path file = root.resolve(skillName).resolve("SKILL.md").normalize();
            if (!file.startsWith(root)) return "";
            try { text = Files.readString(file); } catch (IOException e) { return ""; }
        } else {
            try (InputStream stream = classLoader().getResourceAsStream(
                    "packs/" + pack.manifest().getId() + "/skills/" + skillName + "/SKILL.md")) {
                if (stream == null) return "";
                text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) { return ""; }
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("description:")) {
                String value = trimmed.substring("description:".length()).trim();
                return value.length() >= 2 && (value.startsWith("\"") || value.startsWith("'"))
                        ? value.substring(1, value.length() - 1) : value;
            }
        }
        return "";
    }

    private static ClassLoader classLoader() {
        ClassLoader loader = PackResources.class.getClassLoader();
        if (loader == null) loader = ClassLoader.getSystemClassLoader();
        if (loader == null) throw new IllegalStateException("应用类加载器不可用");
        return loader;
    }
}
