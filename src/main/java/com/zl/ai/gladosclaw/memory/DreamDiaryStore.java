package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.ActorScopes;
import com.zl.ai.gladosclaw.util.FileWriteCoordinator;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Getter
/**
 * 人类可读的梦境日记 {@code DREAMS.md}（需求 §10.5）。
 *
 * <p>文件按稳定分区组织：</p>
 * <pre>
 * # Dream Diary
 *
 * ## 2026-09-25 对话日记
 * &lt;!-- diary:2026-09-25:start --&gt; … &lt;!-- diary:2026-09-25:end --&gt;
 *
 * ## Dreaming Run Log
 * &lt;!-- run-log:start --&gt; … &lt;!-- run-log:end --&gt;
 *
 * ## 用户手动备注
 * &lt;!-- manual-notes:start --&gt; … &lt;!-- manual-notes:end --&gt;
 * </pre>
 *
 * <p>自动更新只修改标记区，绝不覆盖用户手动备注区。旧版无标记的 {@code DREAMS.md}
 * 首次写入前会先备份并迁移到分区结构（§10.5 兼容读取 + 迁移前备份）。</p>
 *
 * <p>写入与工作空间编辑器的保存共用 {@link FileWriteCoordinator} 的按路径锁，
 * 因此不会出现"用户保存覆盖刚生成的日记"或"后台追加覆盖用户手工修改"（§10.4）。</p>
 *
 * <p>日记内容永远不是记忆晋升来源。</p>
 */
public final class DreamDiaryStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.dream-diary");

    /** 运行流水区标记。 */
    public static final String RUN_LOG_START = "<!-- run-log:start -->";
    public static final String RUN_LOG_END = "<!-- run-log:end -->";
    /** 用户手动备注区标记。 */
    public static final String MANUAL_NOTES_START = "<!-- manual-notes:start -->";
    public static final String MANUAL_NOTES_END = "<!-- manual-notes:end -->";

    /** 日记分区标题行。 */
    private static final String RUN_LOG_HEADING = "## Dreaming Run Log";
    private static final String MANUAL_NOTES_HEADING = "## 用户手动备注";
    private static final String FILE_TITLE = "# Dream Diary";

    /** 日记分区标记：{@code <!-- diary:2026-09-25:start -->} 或按用户隔离的
     * {@code <!-- diary:alice:2026-09-25:start -->}（需求 §13.6）。 */
    private static final Pattern DIARY_START = Pattern.compile(
            "<!--\\s*diary:(?:([A-Za-z0-9._-]+):)?(\\d{4}-\\d{2}-\\d{2}):start\\s*-->");
    private static final Pattern DIARY_END = Pattern.compile(
            "<!--\\s*diary:(?:[A-Za-z0-9._-]+:)?(\\d{4}-\\d{2}-\\d{2}):end\\s*-->");
    /** 日记分区标题行（含按用户隔离的 {@code ## alice:2026-09-25 对话日记} 形态）。 */
    private static final Pattern DIARY_HEADING = Pattern.compile(
            "^##\\s+(?:[A-Za-z0-9._-]+:)?\\d{4}-\\d{2}-\\d{2}\\s+对话日记\\s*$");
    /** 日期合法性：只接受 ISO 自然日，避免把任意字符串写进文件。 */
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final Path file;
    private final ZoneId zone;

    public DreamDiaryStore(String workspace) {
        this(workspace, "");
    }

    public DreamDiaryStore(String workspace, String timezone) {
        Path root = Path.of(workspace == null || workspace.isBlank() ? "." : workspace);
        Path upper = root.resolve("DREAMS.md");
        Path lower = root.resolve("dreams.md");
        this.file = Files.exists(upper) || !Files.exists(lower) ? upper : lower;
        this.zone = resolveZone(timezone);
    }

    // ==================== 读取 ====================

    public synchronized String read() {
        return readQuietly();
    }

    /** 运行流水区内容（不含标记）。 */
    public synchronized String readRunLog() {
        return section(readQuietly(), RUN_LOG_START, RUN_LOG_END);
    }

    /** 用户手动备注区内容（不含标记）；分区缺失时返回空串。 */
    public synchronized String readManualNotes() {
        return section(readQuietly(), MANUAL_NOTES_START, MANUAL_NOTES_END);
    }

    /** 某天的对话日记分区内容（不含标记）；未生成时返回空串。 */
    public synchronized String readDiarySection(String date) {
        return readDiarySection(null, date);
    }

    /**
     * 某用户某天的对话日记分区内容（不含标记）；未生成时返回空串。
     *
     * @param actor 用户标识；为 null 时读取共享的旧式分区 {@code <!-- diary:<date>:start -->}。
     *              非 null 但不可用于隔离存储时返回空串（fail closed），不返回任何用户的分区。
     */
    public synchronized String readDiarySection(String actor, String date) {
        if (!isValidDate(date)) return "";
        if (actor == null) return section(readQuietly(), diaryStart(null, date), diaryEnd(date));
        String scope = ActorScopes.normalize(actor);
        if (scope == null) return "";
        return section(readQuietly(), diaryStart(scope, date), diaryEnd(date));
    }

    /**
     * 当前用户可见的 DREAMS.md 内容（需求 §13.6）。
     *
     * <p>DREAMS.md 是工作空间共享文件，运行流水与手动备注对所有用户可见，但<b>其他
     * 用户的日记分区必须被剔除</b>：否则工作空间编辑器里的 DREAMS.md 就成了跨用户
     * 读取日记的旁路。actor 为 null 表示非隔离模式（原样返回）；actor 非 null 但不可
     * 用于隔离存储时返回空串，绝不退化成"看得到全部"。</p>
     */
    public synchronized String readFor(String actor) {
        String content = readQuietly();
        if (actor == null) return content;
        String scope = ActorScopes.normalize(actor);
        if (scope == null) return "";
        return stripForeignDiarySections(content, scope);
    }

    /**
     * 内容里是否含有任一"按用户隔离"的日记分区（带 actor 段）。
     *
     * <p>仅凭"包含 {@code diary:} 字样"判断会误伤正文里写了这个词的文件，因此用与
     * 读取同一套标记正则匹配。</p>
     */
    private static boolean hasAnyScopedDiarySection(String content) {
        if (content == null || content.isEmpty()) return false;
        var matcher = DIARY_START.matcher(content);
        while (matcher.find()) {
            if (matcher.group(1) != null) return true;
        }
        return false;
    }

    /** 剔除所有不属于 {@code scope} 的日记分区（含标题行与起止标记）。 */
    private static String stripForeignDiarySections(String content, String scope) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n", -1);
        List<String> kept = new ArrayList<>(lines.length);
        boolean dropping = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (DIARY_END.matcher(trimmed).matches()) {
                if (dropping) {
                    dropping = false;
                    continue;
                }
            }
            var start = DIARY_START.matcher(trimmed);
            if (start.matches()) {
                String owner = start.group(1);
                // 验收 §1 P0：他人分区被丢弃，旧式共享分区在隔离模式下同样不暴露，
                // 因此判断"保留"而不是"丢弃"，两个条件都只在一个分支里表达。
                // 大小写不敏感地匹配：标识本身已折叠小写，这里宽一点只会多过滤历史
                // 手工写入的变体，不会把他人分区放行。
                boolean keep = owner != null && owner.equalsIgnoreCase(scope);
                if (keep) {
                    kept.add(line);
                    continue;
                }
                // 丢弃分区：连带它的标题行一起去掉（标题在标记之前，已进入 kept）
                dropping = true;
                removeTrailingDiaryHeading(kept);
                continue;
            }
            if (dropping) continue;
            kept.add(line);
        }
        return String.join("\n", kept);
    }

    /** 丢掉刚刚写入的日记标题行（与它所属的分区一起被剔除）。 */
    private static void removeTrailingDiaryHeading(List<String> kept) {
        if (kept.isEmpty()) return;
        int last = kept.size() - 1;
        while (last >= 0 && kept.get(last).isBlank()) last--;
        if (last >= 0 && DIARY_HEADING.matcher(kept.get(last).trim()).matches()) {
            for (int index = kept.size() - 1; index >= last; index--) {
                kept.remove(index);
            }
        }
    }

    // ==================== 写入 ====================

    /**
     * 追加一条梦境运行流水。
     *
     * <p>只写 {@code run-log} 标记区：用户手动备注区与已生成的日记分区不受影响。</p>
     */
    public synchronized void append(String heading, String body) {
        String title = heading == null || heading.isBlank() ? "Dreaming" : heading.trim();
        String content = body == null ? "" : body.trim();
        Instant now = Instant.now();
        String entry = "\n## " + title + " - " + ZonedDateTime.ofInstant(now, zone)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) + "\n\n"
                + (content.isBlank() ? "- No details recorded." : content) + "\n";
        mutate(existing -> insertBeforeMarker(migrateIfLegacy(existing), RUN_LOG_END, entry));
    }

    /**
     * 写入/替换某天的对话日记分区（需求 §5.7 按日期更新，不追加）。
     *
     * <p>分区不存在时插入到运行流水区之前，保持"日记在上、运行流水在下"的阅读顺序。</p>
     */
    public synchronized void writeDiarySection(String date, String body) {
        writeDiarySection(null, date, body);
    }

    /**
     * 写入/替换某用户某天的对话日记分区（需求 §5.7 按日期更新，不追加）。
     *
     * <p>分区不存在时插入到运行流水区之前，保持"日记在上、运行流水在下"的阅读顺序。
     * 按 actor + 日期定位分区，因此一个用户的写入不会覆盖另一个用户的日记。</p>
     *
     * @param actor 用户标识；为 null 时写入共享的旧式分区。非 null 但不可用于隔离
     *              存储时拒绝写入，绝不把注入内容当标记写进文件。
     */
    public synchronized void writeDiarySection(String actor, String date, String body) {
        if (!isValidDate(date)) {
            throw new IllegalArgumentException("diary date must be an ISO local date: " + date);
        }
        if (actor != null && ActorScopes.normalize(actor) == null) {
            throw new IllegalArgumentException("diary actor is not usable for isolation");
        }
        String scope = actor == null ? null : ActorScopes.normalize(actor);
        String sectionBody = body == null ? "" : body.trim();
        mutate(existing -> {
            String content = migrateIfLegacy(existing);
            String start = diaryStart(scope, date);
            String end = diaryEnd(date);
            String block = diaryHeading(scope, date) + "\n" + start + "\n"
                    + (sectionBody.isEmpty() ? "" : sectionBody + "\n") + end + "\n";
            int startIndex = content.indexOf(start);
            int endIndex = content.indexOf(end);
            if (startIndex >= 0 && endIndex > startIndex) {
                // 连同分区标题一起替换：标题行在 start 标记之前。
                // 旧分区结束标记后紧跟的换行要一并吃掉，否则每次重写都会多出一个空行，
                // 幂等重试（验收 §3 P1）就不再幂等。
                int headingIndex = headingStartBefore(content, startIndex);
                int tail = endIndex + end.length();
                if (tail < content.length() && content.charAt(tail) == '\n') tail++;
                return content.substring(0, headingIndex) + block + content.substring(tail);
            }
            return insertBeforeHeading(content, RUN_LOG_HEADING, block + "\n");
        });
    }

    /**
     * 合并用户提交的 DREAMS.md 内容与磁盘上的其他用户日记分区（需求 §13.6）。
     *
     * <p>工作空间编辑器读到的是"过滤掉他人日记"的视图，直接保存会把磁盘上他人的
     * 分区一起删掉。这里在同一把写锁内把他人分区按原顺序插回（位置取提交内容里
     * 运行流水标题之前），因此：他人日记既不会被覆盖，也不会因为这次保存而暴露给
     * 保存者。</p>
     *
     * <p>除了丢失，还要防"复活"：磁盘上已经不存在、却被整体写入重新带回来的 {@code scope}
     * 分区也必须剔除——否则旧版本内容会在正式标记区之外以纯文本形式复活，既绕过了
     * 读取过滤，也让未来按日期回写时出现两份同名分区。</p>
     *
     * @param submitted 用户提交的完整文件内容（已过滤）
     * @param actor     当前用户；为 null 时原样返回提交内容（非隔离模式）
     */
    public synchronized String mergeForeignSections(String submitted, String actor) {
        String content = submitted == null ? "" : submitted;
        if (actor == null) return content;
        String scope = ActorScopes.normalize(actor);
        if (scope == null) return content;
        synchronized (FileWriteCoordinator.lockFor(file)) {
            String onDisk = readQuietly();
            String foreign = extractForeignDiarySections(onDisk, scope);
            Set<String> ownDates = new HashSet<>(diaryDates(onDisk, scope));
            String cleaned = stripStaleOwnSections(content, scope, ownDates);
            return foreign.isBlank() ? cleaned
                    : insertBeforeHeading(cleaned, RUN_LOG_HEADING, foreign);
        }
    }

    /**
     * 剔除提交内容里不能由客户端决定的日记分区，保留只有两类：
     * <ul>
     *   <li>未标注归属的旧式分区（{@code owner == null}）：归属流程尚未认领，原样保留；</li>
     *   <li>本用户<b>且磁盘上确实存在</b>的分区：这是正常的"保存我的视图"。</li>
     * </ul>
     *
     * <p>其余一律丢弃，包括<b>他人所有</b>的分区。他人的内容必须以磁盘为准，
     * 由 {@link #extractForeignDiarySections} 在合并时重新插入——否则客户端只要在提交体里
     * 写一段 {@code <!-- diary:bob:<date>:start -->} 就能把伪造内容塞进 bob 的日记分区，
     * 而且因为分区定位用 {@code indexOf}（只认第一次出现），bob 之后正常写入也清不掉它。</p>
     */
    private static String stripStaleOwnSections(String content, String scope, Set<String> ownDates) {
        if (content == null || content.isEmpty()) return content;
        String[] lines = content.split("\n", -1);
        List<String> kept = new ArrayList<>(lines.length);
        boolean dropping = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (DIARY_END.matcher(trimmed).matches()) {
                if (dropping) {
                    dropping = false;
                    continue;
                }
            }
            var start = DIARY_START.matcher(trimmed);
            if (start.matches()) {
                String owner = start.group(1);
                boolean keepUnscoped = owner == null;
                boolean keepLiveOwnSection = owner != null && owner.equalsIgnoreCase(scope)
                        && ownDates.contains(start.group(2));
                if (keepUnscoped || keepLiveOwnSection) {
                    kept.add(line);
                    continue;
                }
                // 他人分区（磁盘为准，稍后合并插入）或本用户已失效分区：丢弃
                dropping = true;
                removeTrailingDiaryHeading(kept);
                continue;
            }
            if (dropping) continue;
            kept.add(line);
        }
        return String.join("\n", kept);
    }

    /** 提取磁盘内容中不属于 {@code scope} 的日记分区（含标题行与起止标记）。 */
    private static String extractForeignDiarySections(String content, String scope) {
        if (content == null || content.isEmpty()) return "";
        StringBuilder builder = new StringBuilder();
        String[] lines = content.split("\n", -1);
        boolean capturing = false;
        for (String line : lines) {
            String trimmed = line.trim();
            var start = DIARY_START.matcher(trimmed);
            if (start.matches()) {
                String owner = start.group(1);
                capturing = owner == null || !owner.equalsIgnoreCase(scope);
                if (capturing) builder.append('\n');
            }
            if (capturing) builder.append(line).append('\n');
            if (capturing && DIARY_END.matcher(trimmed).matches()) {
                capturing = false;
            }
        }
        return builder.toString().strip();
    }

    /** 整体覆写日记（Grounded Backfill Reset/Rollback 删除标记条目时使用）。 */
    public synchronized void write(String content) {
        synchronized (FileWriteCoordinator.lockFor(file)) {
            atomicWrite(content == null ? "" : content);
        }
    }

    // ==================== 旧式共享分区的认领（需求 §13.6 / 验收 §1 P1） ====================

    /**
     * 尚未归属任何用户的旧式共享日记分区（{@code <!-- diary:<date>:start -->}）。
     *
     * <p>隔离启用前生成的日记没有 actor 段，隔离后不对任何用户可见。这里把它们列出来，
     * 让用户可以按日期显式认领；<b>不根据会话键、文件名或当前 owner 猜测归属</b>。</p>
     *
     * @return 日期 → 分区正文（按日期升序）
     */
    public synchronized Map<String, String> legacyDiarySections() {
        Map<String, String> sections = new java.util.TreeMap<>();
        String content = readQuietly();
        var matcher = DIARY_START.matcher(content);
        while (matcher.find()) {
            String owner = matcher.group(1);
            if (owner != null) continue;
            String date = matcher.group(2);
            String end = diaryEnd(date);
            int start = matcher.end();
            int endIndex = content.indexOf(end, start);
            if (endIndex < 0) continue;
            sections.put(date, content.substring(start, endIndex).strip());
        }
        return sections;
    }

    /**
     * 把某天的旧式共享分区认领给指定用户：原位置替换为带 actor 的分区。
     *
     * <p>迁移前先备份整份文件（失败即抛错、原文件不变），成功后按日期替换而不是追加，
     * 因此重复调用是幂等的。该日期已经有本用户分区时拒绝认领，避免出现两个分区。</p>
     *
     * @return true 表示本次确实完成了迁移；false 表示没有该日期的旧式分区
     */
    public synchronized boolean claimLegacySection(String actor, String date) {
        if (!isValidDate(date)) {
            throw new IllegalArgumentException("diary date must be an ISO local date: " + date);
        }
        String scope = ActorScopes.normalize(actor);
        if (scope == null) {
            throw new IllegalArgumentException("diary actor is not usable for isolation");
        }
        synchronized (FileWriteCoordinator.lockFor(file)) {
            String existing = readQuietly();
            String legacyStart = diaryStart(null, date);
            String end = diaryEnd(date);
            int startIndex = existing.indexOf(legacyStart);
            if (startIndex < 0) return false;
            int endIndex = existing.indexOf(end, startIndex);
            if (endIndex < 0) return false;
            if (existing.indexOf(diaryStart(scope, date)) >= 0) {
                throw new IllegalStateException("该日期已存在你的日记分区，无法认领历史分区");
            }
            // 迁移前备份：失败时原文件保持原样，历史日记不会因为认领而丢失
            backup(existing);
            String body = existing.substring(startIndex + legacyStart.length(), endIndex).strip();
            String block = diaryHeading(scope, date) + "\n" + diaryStart(scope, date) + "\n"
                    + (body.isEmpty() ? "" : body + "\n") + end + "\n";
            int headingIndex = headingStartBefore(existing, startIndex);
            int tail = endIndex + end.length();
            if (tail < existing.length() && existing.charAt(tail) == '\n') tail++;
            atomicWrite(existing.substring(0, headingIndex) + block + existing.substring(tail));
            logger.info("Legacy shared diary section claimed", Map.of(
                    "date", date, "scope", scope));
            return true;
        }
    }

    // ==================== 分区与迁移 ====================

    /**
     * 确保文件具备分区结构。
     *
     * <p>旧版 {@code DREAMS.md} 没有标记：此时先把原文整体备份到
     * {@code DREAMS.md.bak-<时间戳>}，再把原内容收进运行流水区，之后所有自动写入
     * 都只动标记区。备份失败则放弃迁移并抛错，绝不静默改写用户文件。</p>
     */
    String migrateIfLegacy(String existing) {
        if (existing != null && existing.contains(RUN_LOG_START) && existing.contains(RUN_LOG_END)) {
            return existing;
        }
        String original = existing == null ? "" : existing;
        // 验收 §1 P0：删除不支持"按用户合并"——共享文件一旦被删，所有用户的日记分区
        // 一起消失。无 scope 的整体迁移会丢掉按用户隔离的分区，因此先明确拒绝，
        // 再备份——否则每次被拒的提交都会先落一份无意义的 .bak 文件（run-log 迁移）。
        if (hasAnyScopedDiarySection(original)) {
            throw new IllegalStateException(
                    "DREAMS.md 含有按用户隔离的日记分区，不能按共享文件整体迁移或删除");
        }
        if (!original.isBlank()) {
            backup(original);
        }
        StringBuilder migrated = new StringBuilder(FILE_TITLE).append("\n\n")
                .append(RUN_LOG_HEADING).append("\n")
                .append(RUN_LOG_START).append("\n");
        String legacyBody = stripTitle(original);
        if (!legacyBody.isBlank()) {
            migrated.append("\n").append(legacyBody).append("\n");
        }
        migrated.append(RUN_LOG_END).append("\n\n")
                .append(MANUAL_NOTES_HEADING).append("\n")
                .append(MANUAL_NOTES_START).append("\n\n")
                .append(MANUAL_NOTES_END).append("\n");
        return migrated.toString();
    }

    /** 去掉文件标题行，保留其余原文；用于把旧内容收进运行流水区。 */
    private static String stripTitle(String content) {
        String trimmed = content == null ? "" : content.strip();
        if (trimmed.startsWith(FILE_TITLE)) {
            trimmed = trimmed.substring(FILE_TITLE.length());
        }
        return trimmed.strip();
    }

    private void backup(String original) {
        // 需求 §4.5：备份名带毫秒 + 随机尾段，并用 CREATE_NEW 保证原子唯一——
        // 同一秒内多次认领/重试不再互相覆盖同名备份，冲突时 fail closed 放弃迁移。
        Path backup = file.resolveSibling(file.getFileName()
                + ".bak-" + DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
                        .format(ZonedDateTime.now(zone))
                + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(backup, original, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
            logger.info("Backed up legacy dream diary before section migration", Map.of(
                    "backup", backup.getFileName().toString()));
        } catch (IOException e) {
            throw new IllegalStateException("Unable to back up Dream Diary before migration", e);
        }
    }

    private static String section(String content, String startMarker, String endMarker) {
        if (content == null) return "";
        int start = content.indexOf(startMarker);
        if (start < 0) return "";
        int end = content.indexOf(endMarker, start + startMarker.length());
        if (end < 0) return "";
        return content.substring(start + startMarker.length(), end).strip();
    }

    private static String insertBeforeMarker(String content, String marker, String block) {
        int index = content.indexOf(marker);
        if (index < 0) return content + "\n" + block;
        return content.substring(0, index) + block + content.substring(index);
    }

    /** 在指定标题行之前插入内容；标题不存在时追加到末尾。 */
    private static String insertBeforeHeading(String content, String heading, String block) {
        int index = content.indexOf("\n" + heading);
        if (index < 0) {
            return content.stripTrailing() + "\n\n" + block;
        }
        return content.substring(0, index + 1) + block + content.substring(index + 1);
    }

    /**
     * 找到某标记所在分区的标题行起点（标题行紧邻标记之前）。
     *
     * <p>只认<b>紧邻 start 标记、中间仅空行、且符合日记标题形态</b>的那一行；找不到就
     * 退回标记位置。绝不用 {@code lastIndexOf} 向上越过 run-log / manual-notes / 他人
     * 日记标题——无标题旧分区那样会误删前一个分区的标题（需求 §4.5：旧分区标题边界）。</p>
     */
    private static int headingStartBefore(String content, int markerIndex) {
        int cursor = markerIndex - 1;
        while (cursor >= 0) {
            int lineEnd = content.lastIndexOf('\n', cursor);
            if (lineEnd < 0) return markerIndex;
            int lineStart = content.lastIndexOf('\n', lineEnd - 1) + 1;
            String line = content.substring(lineStart, lineEnd).trim();
            if (line.isEmpty()) {
                cursor = lineStart - 1;
                continue;
            }
            return DIARY_HEADING.matcher(line).matches() ? lineStart : markerIndex;
        }
        return markerIndex;
    }

    private static String diaryStart(String scope, String date) {
        return scope == null || scope.isBlank()
                ? "<!-- diary:" + date + ":start -->"
                : "<!-- diary:" + scope + ":" + date + ":start -->";
    }

    private static String diaryEnd(String date) {
        return "<!-- diary:" + date + ":end -->";
    }

    private static String diaryHeading(String scope, String date) {
        return scope == null || scope.isBlank()
                ? "## " + date + " 对话日记"
                : "## " + scope + ":" + date + " 对话日记";
    }

    public static boolean isValidDate(String date) {
        return date != null && ISO_DATE.matcher(date).matches();
    }

    /** 已写入日记分区的日期列表（升序）。 */
    public synchronized List<String> diaryDates() {
        return diaryDates(null);
    }

    /**
     * 某用户可见的日记分区日期列表（升序）。
     *
     * <p>隔离模式下只统计属于该用户的分区；旧式共享分区不属于任何用户，不计入。</p>
     */
    public synchronized List<String> diaryDates(String actor) {
        return diaryDates(readQuietly(), actor);
    }

    /** 从给定内容里解析某用户可见的日记分区日期（升序）。 */
    private static List<String> diaryDates(String content, String actor) {
        List<String> dates = new ArrayList<>();
        String scope = ActorScopes.normalize(actor);
        var matcher = DIARY_START.matcher(content == null ? "" : content);
        while (matcher.find()) {
            String owner = matcher.group(1);
            if (scope == null) {
                if (owner == null) dates.add(matcher.group(2));
            } else if (owner != null && owner.equalsIgnoreCase(scope)) {
                dates.add(matcher.group(2));
            }
        }
        dates.sort(String::compareTo);
        return dates;
    }

    // ==================== 内部工具 ====================

    /** 读取 → 变换 → 原子写回，全程持有按路径锁。 */
    private void mutate(java.util.function.UnaryOperator<String> transform) {
        synchronized (FileWriteCoordinator.lockFor(file)) {
            String existing = readQuietly();
            String updated = transform.apply(existing);
            if (updated == null || updated.equals(existing)) return;
            atomicWrite(updated);
        }
    }

    private String readQuietly() {
        try {
            return Files.exists(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static ZoneId resolveZone(String timezone) {
        if (timezone == null || timezone.isBlank()) return ZoneId.systemDefault();
        try {
            return ZoneId.of(timezone.trim());
        } catch (RuntimeException ignored) {
            return ZoneId.systemDefault();
        }
    }

    private void atomicWrite(String content) {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // 失败时清掉临时文件：它装着整份合并后的日记，留在工作空间根目录里
            // 会成为一个不受隔离保护、却含所有用户日记分区的可读文件。
            deleteQuietly(temp);
            throw new IllegalStateException("Unable to write Dream Diary", e);
        } finally {
            // move 成功时 temp 已不存在；deleteQuietly 幂等，兜住"移动成功但残留"的极端情况
            deleteQuietly(temp);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            logger.warn("Failed to clean up Dream Diary temp file", Map.of(
                    "path", path.getFileName() == null ? "" : path.getFileName().toString()));
        }
    }
}
