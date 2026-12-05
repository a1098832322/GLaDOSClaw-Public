package com.zl.ai.gladosclaw.capability.learning;

import com.zl.ai.gladosclaw.capability.CapabilityPack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Appends bounded user corrections to a pack's separate local learned.md file.
 * Pack source files and the content-hash inputs are never modified. Builtin packs are
 * learned under the same localRoot/&lt;id&gt;/learned.md convention.
 */
public final class PackLearningStore {
    public static final int MAX_EXCERPT_CHARS = 2000;
    public static final int MAX_FILE_BYTES = 64 * 1024;
    private static final Pattern ID = Pattern.compile("[a-z0-9-]{2,32}");
    private static final Pattern CORRECTION = Pattern.compile(
            "不是|不要|不应|别再|你错了|不对|应该|应当|请改|改成|应该是|"
                    + "(?i:wrong|incorrect|instead|do not|don't|should)");
    private static final Pattern GENERIC = Pattern.compile(
            "(?i)(你错了|不对|错了|wrong|incorrect|no|不是|不要|别)[!！。.\\s]*");

    private final Path localRoot;
    private final Clock clock;
    private final Object lock = new Object();

    public PackLearningStore(Path localRoot) {
        this(localRoot, Clock.systemUTC());
    }

    public PackLearningStore(Path localRoot, Clock clock) {
        if (localRoot == null) throw new IllegalArgumentException("localRoot must not be null");
        this.localRoot = localRoot.toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public enum Status { APPENDED, DUPLICATE, IGNORED, LIMIT_REACHED }

    public record Result(Status status, Path path, String excerpt) {
        public boolean appended() { return status == Status.APPENDED; }
    }

    /** Extracts the learnable correction without writing, useful for preview and tests. */
    public String extract(String userCorrection) {
        if (userCorrection == null || userCorrection.isBlank()) return "";
        String sanitized = sanitize(userCorrection);
        if (sanitized.length() < 6 || !CORRECTION.matcher(sanitized).find()) return "";
        if (GENERIC.matcher(sanitized).matches()) return "";
        // A bare instruction such as "不要" or "你错了，重写" carries no reusable lesson.
        String semantic = sanitized.replaceAll("(?i)(你错了|不对|错了|wrong|incorrect|不是|不要|别|请|应该|应当|"
                + "instead|do not|don't|should|重写|一下|这个|那个|就是|了|，|,|。|\\.|!|！|\\s)", "");
        if (semantic.length() < 2) return "";
        return sanitized;
    }

    /**
     * Only a loaded published pack may be learned. No arbitrary file path is accepted.
     * The normalized full correction is used for exact/near-duplicate suppression.
     */
    public Result append(CapabilityPack.Loaded pack, String userCorrection) throws IOException {
        if (pack == null || pack.manifest() == null) throw new IllegalArgumentException("pack must not be null");
        String id = pack.manifest().getId();
        if (!ID.matcher(id == null ? "" : id).matches() || id.startsWith("-") || id.endsWith("-")) {
            throw new IllegalArgumentException("invalid pack id");
        }
        if (!"published".equals(pack.manifest().getStatus())) {
            throw new IllegalArgumentException("only published packs can be learned");
        }
        String excerpt = extract(userCorrection);
        Path path = localRoot.resolve(id).resolve("learned.md").normalize();
        if (excerpt.isEmpty()) return new Result(Status.IGNORED, path, "");
        if (!path.startsWith(localRoot)) throw new IllegalArgumentException("invalid learning path");

        synchronized (lock) {
            ensureSafePath(path);
            String existing = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(path, StandardCharsets.UTF_8) : "";
            String normalized = normalize(excerpt);
            for (String line : existing.split("\\R")) {
                String old = line.replaceFirst("^- \\d{4}-\\d{2}-\\d{2}: ", "").trim();
                if (normalize(old).equals(normalized)) return new Result(Status.DUPLICATE, path, excerpt);
            }
            String line = "- " + LocalDate.now(clock.withZone(ZoneOffset.UTC)) + ": " + excerpt + "\n";
            long newSize = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    ? Files.size(path) + line.getBytes(StandardCharsets.UTF_8).length
                    : line.getBytes(StandardCharsets.UTF_8).length;
            if (newSize > MAX_FILE_BYTES) return new Result(Status.LIMIT_REACHED, path, excerpt);
            Files.writeString(path, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            return new Result(Status.APPENDED, path, excerpt);
        }
    }

    /** Reads only the fixed learned.md location. */
    public String read(String packId) throws IOException {
        if (packId == null || !ID.matcher(packId).matches() || packId.startsWith("-") || packId.endsWith("-")) {
            throw new IllegalArgumentException("invalid pack id");
        }
        Path path = localRoot.resolve(packId).resolve("learned.md").normalize();
        synchronized (lock) {
            ensureSafePath(path);
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(path, StandardCharsets.UTF_8) : "";
        }
    }

    private void ensureSafePath(Path path) throws IOException {
        Path parent = path.getParent();
        if (Files.isSymbolicLink(localRoot) || Files.isSymbolicLink(parent) || Files.isSymbolicLink(path)) {
            throw new IOException("learning path must not contain symbolic links");
        }
        Files.createDirectories(parent);
        // Re-check after creation to avoid following a link installed by another process.
        if (Files.isSymbolicLink(localRoot) || Files.isSymbolicLink(parent) || Files.isSymbolicLink(path)) {
            throw new IOException("learning path must not contain symbolic links");
        }
    }

    private static String sanitize(String value) {
        String clean = value.replace("\u0000", "")
                .replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "")
                .replaceAll("\\s+", " ").trim();
        if (clean.length() <= MAX_EXCERPT_CHARS) return clean;
        // Do not split a surrogate pair at the bound.
        int end = MAX_EXCERPT_CHARS;
        if (Character.isHighSurrogate(clean.charAt(end - 1))) end--;
        return clean.substring(0, end);
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", "");
    }
}
