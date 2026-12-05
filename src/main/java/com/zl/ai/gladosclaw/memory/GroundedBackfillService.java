package com.zl.ai.gladosclaw.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Grounded 历史回填（FR-DR-R08）。
 *
 * <p>三项操作与硬约束：</p>
 * <ul>
 *   <li><b>Backfill</b>：扫描归档历史（MEMORIES_ARCHIVE.json），向 DREAMS.md 写
 *       带 {@code <!-- grounded-backfill:id=... -->} 可逆标记的条目；
 *       可选 {@code stageShortTerm} 把候选喂回正常 Deep 晋升通道（保留原 provenance）；</li>
 *   <li><b>Reset</b>：只删除 DREAMS.md 中带回填标记的条目，并归档已暂存的回填短时条目；</li>
 *   <li><b>Clear Grounded</b>：只删除"曾回填暂存但无实时召回支撑"的短时条目
 *       （source=grounded_backfill 且未被召回）；</li>
 *   <li><b>Rollback</b>：清除本轮产物（标记条目 + 游标），不触碰正常日记条目与实时召回。</li>
 * </ul>
 * <p>三项操作均<b>不直接修改 MEMORY.md</b>。</p>
 */
@RequiredArgsConstructor
public class GroundedBackfillService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.backfill");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    /** 回填条目在 DREAMS.md 中的可逆标记前缀。 */
    public static final String BACKFILL_MARKER = "<!-- grounded-backfill:";
    private static final String GROUNDED_SOURCE = "grounded_backfill";

    private final MemoryStore memoryStore;
    private final DreamDiaryStore diary;
    private final String workspace;

    // ==================== 游标（版本化持久化） ====================

    private Path cursorFile() {
        return Paths.get(workspace, "memory", "dreaming", "backfill-cursor.json");
    }

    public static class Cursor {
        public String lastRunAt = Instant.now().toString();
        public int scannedCount;
        public List<String> writtenMarkers = new ArrayList<>();
    }

    Cursor loadCursor() throws IOException {
        Path file = cursorFile();
        if (!java.nio.file.Files.exists(file)) return new Cursor();
        var read = AtomicJsonStore.readVersioned(file, MAPPER, 1, Cursor.class);
        return read.data() == null ? new Cursor() : read.data();
    }

    private void saveCursor(Cursor cursor) throws IOException {
        AtomicJsonStore.writeVersioned(cursorFile(), MAPPER, 1, cursor);
    }

    // ==================== Backfill ====================

    /**
     * 扫描归档历史并写可逆回填条目（幂等：已回填的条目跳过）。
     *
     * @param stageShortTerm true 时把候选同时喂回正常 Deep 晋升通道（保留原 provenance）
     */
    public synchronized Map<String, Object> backfill(boolean stageShortTerm) throws IOException {
        Cursor cursor = loadCursor();
        List<MemoryEntry> archive = loadArchive();
        List<MemoryEntry> staged = new ArrayList<>();
        List<String> markers = new ArrayList<>();
        StringBuilder section = new StringBuilder();
        for (MemoryEntry entry : archive) {
            String id = backfillId(entry);
            if (cursor.writtenMarkers.contains(id)) continue; // 幂等
            markers.add(id);
            section.append("- ").append(bounded(entry.getContent(), 160))
                    .append(' ').append(BACKFILL_MARKER).append("id=").append(id)
                    .append(" date=").append(entry.getCreatedAt() == null ? "" : entry.getCreatedAt())
                    .append(" -->\n");
            if (stageShortTerm) staged.add(stageForDeep(entry));
        }
        if (!markers.isEmpty()) {
            diary.append("Grounded Backfill", section.toString());
            cursor.writtenMarkers.addAll(markers);
            cursor.scannedCount = archive.size();
            cursor.lastRunAt = Instant.now().toString();
            saveCursor(cursor);
        }
        if (!staged.isEmpty()) {
            memoryStore.appendEntries(staged);
        }
        logger.info("Grounded backfill completed", Map.of(
                "written", markers.size(), "staged", staged.size()));
        return result("backfill", markers.size(), Map.of(
                "staged", staged.size(), "totalArchived", archive.size()));
    }

    /**
     * 回填候选喂回 Deep 通道时保留原 provenance（不可信的归档条目仍不得晋升），
     * 并<b>完整复制</b>原召回证据（DR-10：不得只复制部分字段或伪造召回）。
     */
    static MemoryEntry stageForDeep(MemoryEntry archived) {
        MemoryEntry staged = new MemoryEntry(archived.getContent(), archived.getImportance(),
                archived.getTags() == null ? List.of() : new ArrayList<>(archived.getTags()),
                GROUNDED_SOURCE, archived.getOrigin(), archived.getSessionKind());
        staged.setRecalled(archived.isRecalled());
        staged.setRecallDerived(archived.isRecallDerived());
        staged.setRecallCount(archived.getRecallCount());
        staged.setRecallQueryKeys(new java.util.LinkedHashSet<>(archived.getRecallQueryKeys()));
        staged.setRelevanceScore(archived.getRelevanceScore());
        staged.setConsolidationCount(archived.getConsolidationCount());
        staged.setLastRecalledAt(archived.getLastRecalledAt());
        return staged;
    }

    // ==================== Reset ====================

    /**
     * 移除回填内容并清除回填游标（DR-10）。
     *
     * <p>删除 DREAMS.md 中带回填标记的条目、归档已暂存的回填条目，并清空
     * {@code writtenMarkers}，使「回到未回填状态」成立——重置后可重新回填相同条目。
     * 正常日记条目与用户自定义内容不受影响。</p>
     */
    public synchronized Map<String, Object> reset() throws IOException {
        int removed = removeMarkedDiaryEntries();
        List<MemoryEntry> staged = memoryStore.getEntries().stream()
                .filter(entry -> GROUNDED_SOURCE.equals(entry.getSource()))
                .toList();
        if (!staged.isEmpty()) memoryStore.archiveEntries(staged);
        Cursor cursor = loadCursor();
        int markersCleared = cursor.writtenMarkers.size();
        cursor.writtenMarkers.clear();
        cursor.scannedCount = 0;
        cursor.lastRunAt = Instant.now().toString();
        saveCursor(cursor);
        logger.info("Grounded backfill reset", Map.of(
                "diaryRemoved", removed, "stagedRemoved", staged.size(),
                "markersCleared", markersCleared));
        return result("reset", removed, Map.of(
                "stagedRemoved", staged.size(), "markersCleared", markersCleared));
    }

    /**
     * 回填操作预览（干跑，不写任何文件）：返回扫描/新增/跳过/归档计数与无变化原因。
     * 供页面"先预览后确认"使用（DR-10）。
     */
    public synchronized Map<String, Object> preview(String operation) throws IOException {
        String op = operation == null || operation.isBlank() ? "backfill" : operation;
        Map<String, Object> detail = new LinkedHashMap<>();
        switch (op) {
            case "backfill" -> {
                Cursor cursor = loadCursor();
                List<MemoryEntry> archive = loadArchive();
                long wouldWrite = archive.stream()
                        .map(GroundedBackfillService::backfillId)
                        .filter(id -> !cursor.writtenMarkers.contains(id))
                        .count();
                detail.put("archivedTotal", archive.size());
                detail.put("wouldWrite", wouldWrite);
                detail.put("skipped", archive.size() - wouldWrite);
                if (archive.isEmpty()) detail.put("reason", "无可读取的归档记忆（MEMORIES_ARCHIVE.json 不存在或为空）");
                else if (wouldWrite == 0) detail.put("reason", "所有归档条目均已回填（可先执行移除回填内容再回填）");
            }
            case "reset" -> {
                int markedLines = countMarkedDiaryLines();
                long staged = memoryStore.getEntries().stream()
                        .filter(entry -> GROUNDED_SOURCE.equals(entry.getSource()))
                        .count();
                int markers = loadCursor().writtenMarkers.size();
                detail.put("diaryEntriesToRemove", markedLines);
                detail.put("stagedToArchive", staged);
                detail.put("markersToClear", markers);
                if (markedLines == 0 && staged == 0 && markers == 0) {
                    detail.put("reason", "当前没有可移除的回填内容");
                }
            }
            case "clear-grounded" -> {
                long unbacked = memoryStore.getEntries().stream()
                        .filter(entry -> GROUNDED_SOURCE.equals(entry.getSource()))
                        .filter(entry -> !entry.isRecalled() && entry.getRecallCount() == 0)
                        .count();
                detail.put("wouldArchive", unbacked);
                if (unbacked == 0) detail.put("reason", "没有未被召回的回填暂存条目");
            }
            default -> detail.put("reason", "未知操作: " + op);
        }
        return result(op + "-preview", 0, detail);
    }

    private int countMarkedDiaryLines() {
        String content = diary.read();
        if (content == null || content.isBlank()) return 0;
        int count = 0;
        for (String line : content.split("\n", -1)) {
            if (line.contains(BACKFILL_MARKER)) count++;
        }
        return count;
    }

    // ==================== Clear Grounded ====================

    /** 只删除无实时召回支撑的 grounded-only 短时条目（未被召回过的回填暂存项）。 */
    public synchronized Map<String, Object> clearGrounded() {
        List<MemoryEntry> unbacked = memoryStore.getEntries().stream()
                .filter(entry -> GROUNDED_SOURCE.equals(entry.getSource()))
                .filter(entry -> !entry.isRecalled() && entry.getRecallCount() == 0)
                .toList();
        if (!unbacked.isEmpty()) memoryStore.archiveEntries(unbacked);
        logger.info("Cleared grounded-only short-term entries", Map.of("removed", unbacked.size()));
        return result("clear-grounded", unbacked.size(), Map.of());
    }

    // ==================== Rollback ====================

    /** 清除本轮产物（标记条目 + 游标），不触碰正常日记与实时召回。 */
    public synchronized Map<String, Object> rollback() throws IOException {
        int removed = removeMarkedDiaryEntries();
        java.nio.file.Files.deleteIfExists(cursorFile());
        logger.info("Grounded backfill rolled back", Map.of("diaryRemoved", removed));
        return result("rollback", removed, Map.of());
    }

    // ==================== 内部工具 ====================

    /** 从 DREAMS.md 中删除所有带回填标记的行；返回删除行数。 */
    private int removeMarkedDiaryEntries() throws IOException {
        String content = diary.read();
        if (content == null || content.isBlank()) return 0;
        List<String> kept = new ArrayList<>();
        int removed = 0;
        for (String line : content.split("\n", -1)) {
            if (line.contains(BACKFILL_MARKER)) {
                removed++;
                continue;
            }
            kept.add(line);
        }
        if (removed > 0) {
            diary.write(String.join("\n", kept));
        }
        return removed;
    }

    private List<MemoryEntry> loadArchive() {
        Path archiveFile = Paths.get(workspace, "memory", "MEMORIES_ARCHIVE.json");
        if (!java.nio.file.Files.exists(archiveFile)) return List.of();
        try {
            String json = AtomicJsonStore.read(archiveFile);
            List<MemoryEntry> entries = MAPPER.readValue(json,
                    MAPPER.getTypeFactory().constructCollectionType(List.class, MemoryEntry.class));
            return entries == null ? List.of() : entries;
        } catch (Exception e) {
            logger.warn("Failed to load archive for backfill", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
    }

    /** 回填条目的稳定 ID（内容 + 创建时间的哈希），保证幂等。 */
    static String backfillId(MemoryEntry entry) {
        String seed = (entry.getContent() == null ? "" : entry.getContent()) + "|"
                + (entry.getCreatedAt() == null ? "" : entry.getCreatedAt());
        return Integer.toHexString(seed.hashCode());
    }

    private static String bounded(String value, int maxChars) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ').trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "…";
    }

    private static Map<String, Object> result(String operation, int affected, Map<String, Object> extra) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("operation", operation);
        result.put("affected", affected);
        result.putAll(extra);
        result.put("note", "回填操作不直接修改 MEMORY.md");
        return result;
    }
}
