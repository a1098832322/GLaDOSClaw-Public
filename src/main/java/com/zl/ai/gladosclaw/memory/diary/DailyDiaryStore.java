package com.zl.ai.gladosclaw.memory.diary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 结构化对话日记的持久化（需求 §5.7）。
 *
 * <p>文件 {@code memory/diary/diaries.json}，按日期保存 {@link DailyDiary}。
 * 同一天采用"按日期更新"而不是无限追加：再次生成会替换同一天的对象并递增
 * {@code version}，因此页面与来源追溯始终读到最新版本。</p>
 *
 * <p>用户隔离（需求 §13.6）：启用团队模式时索引按用户分文件存放
 * （{@code memory/diary/users/&lt;actor&gt;/diaries.json}），一个用户触发的生成
 * 不会覆盖或暴露另一个用户的日记；未启用认证的单用户部署沿用原共享路径。</p>
 */
public final class DailyDiaryStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.diary.store");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final int SCHEMA_VERSION = 1;

    /** 持久化文件外壳。 */
    public static class DiaryFile {
        public Map<String, DailyDiary> diaries = new LinkedHashMap<>();
    }

    private final Path file;
    /**
     * 读取回退链（需求 §13.6）。
     *
     * <p>第一条是当前标识对应的路径（也是唯一写入目标）；后续是历史小写标识对应的
     * 路径。升级前落盘的日记必须还能被读到，否则用户会认为自己的日记丢了。</p>
     */
    private final java.util.List<Path> readCandidates;
    private final Object ioLock = new Object();

    public DailyDiaryStore(String workspace) {
        this(workspace, null);
    }

    /**
     * @param actor 当前用户；为空时使用共享的单用户路径（未启用隔离）
     */
    public DailyDiaryStore(String workspace, String actor) {
        Path root = Paths.get(workspace == null || workspace.isBlank() ? "." : workspace);
        Path base = root.resolve("memory").resolve("diary");
        this.readCandidates = com.zl.ai.gladosclaw.util.ActorScopes
                .scopedReadPaths(base, "diaries.json", actor);
        this.file = com.zl.ai.gladosclaw.util.ActorScopes.scopedPath(base, "diaries.json", actor);
    }

    /** 读取某天的日记；不存在时返回 null（不伪造空对象）。 */
    public DailyDiary get(String date) {
        if (date == null || date.isBlank()) return null;
        synchronized (ioLock) {
            return load().diaries.get(date);
        }
    }

    /** 保存某天的日记（覆盖同日旧版本）。 */
    public void put(DailyDiary diary) {
        if (diary == null || diary.getDate() == null || diary.getDate().isBlank()) return;
        synchronized (ioLock) {
            DiaryFile payload = load();
            payload.diaries.put(diary.getDate(), diary);
            save(payload);
        }
    }

    /** 全部已生成的日记（按日期升序）。 */
    public Map<String, DailyDiary> all() {
        synchronized (ioLock) {
            Map<String, DailyDiary> sorted = new LinkedHashMap<>();
            load().diaries.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            return sorted;
        }
    }

    public Path getFile() {
        return file;
    }

    private DiaryFile load() {
        for (Path candidate : readCandidates) {
            if (!Files.exists(candidate)) continue;
            try {
                var read = AtomicJsonStore.readVersioned(candidate, MAPPER, SCHEMA_VERSION, DiaryFile.class);
                DiaryFile data = read.data();
                if (data == null) continue;
                if (data.diaries == null) data.diaries = new LinkedHashMap<>();
                return data;
            } catch (Exception e) {
                // 损坏文件不能让日记功能整体不可用；退化为空索引并在下次写入时重建。
                logger.warn("Failed to read daily diary index; starting from empty index", Map.of(
                        "path", candidate.toString(),
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        return new DiaryFile();
    }

    private void save(DiaryFile payload) {
        try {
            Files.createDirectories(file.getParent());
            AtomicJsonStore.writeVersioned(file, MAPPER, SCHEMA_VERSION, payload);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist daily diary index", e);
        }
    }
}
