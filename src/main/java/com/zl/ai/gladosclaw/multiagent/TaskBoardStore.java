package com.zl.ai.gladosclaw.multiagent;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * TaskBoard 的存储边界。
 *
 * <p>团队编排只通过本类取得和保存看板，不再直接管理文件路径、缓存和更新时间。
 * 任务业务状态仍由 {@link TaskBoard} 自己维护。</p>
 */
final class TaskBoardStore {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("multiagent.taskboard");

    private final Path teamsDir;
    private final Function<String, Object> lockProvider;
    private final ConcurrentHashMap<String, TaskBoard> boards = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastUpdateTimes = new ConcurrentHashMap<>();

    TaskBoardStore(String teamsDir) {
        this(teamsDir, null);
    }

    TaskBoardStore(String teamsDir, Function<String, Object> lockProvider) {
        this.teamsDir = Path.of(teamsDir).toAbsolutePath().normalize();
        this.lockProvider = lockProvider;
    }

    TaskBoard load(String teamId) {
        validate(teamId);
        synchronized (lockFor(teamId)) {
            return boardFor(teamId).copy();
        }
    }

    /**
     * 只读取每个任务的 {@code createdAt} 与 {@code status}，不做看板深拷贝（ARCH-P1-02）。
     *
     * <p>与 {@link #load} 使用同一把团队锁，快照一致性相同；返回的列表与其中元素
     * 均为新建不可变值，与缓存内部结构完全解耦。</p>
     */
    List<TaskStatusSnapshot> loadTaskStatuses(String teamId) {
        validate(teamId);
        synchronized (lockFor(teamId)) {
            TaskBoard board = boardFor(teamId);
            List<TaskStatusSnapshot> snapshot = new ArrayList<>(board.tasks.size());
            for (TaskBoard.Task task : board.tasks) {
                snapshot.add(new TaskStatusSnapshot(task.createdAt, task.status));
            }
            return snapshot;
        }
    }

    /** Performs a complete read-modify-write under one team lock. */
    <T> T mutate(String teamId, Function<TaskBoard, T> mutation) {
        validate(teamId);
        if (mutation == null) throw new IllegalArgumentException("task board mutation is required");
        try {
            synchronized (lockFor(teamId)) {
                TaskBoard board = boardFor(teamId);
                T result = mutation.apply(board);
                board.save(file(teamId).toFile());
                lastUpdateTimes.put(teamId, System.currentTimeMillis());
                return result;
            }
        } catch (IOException e) {
            logger.warn("Failed to persist task board mutation", java.util.Map.of(
                    "teamId", teamId, "error", e.getMessage() == null ? "io-error" : e.getMessage()));
            throw new IllegalStateException("Failed to persist task board", e);
        }
    }

    void save(String teamId, TaskBoard board) {
        validate(teamId);
        if (board == null) return;
        try {
            synchronized (lockFor(teamId)) {
                board.save(file(teamId).toFile());
            }
            boards.put(teamId, board);
            lastUpdateTimes.put(teamId, System.currentTimeMillis());
        } catch (IOException e) {
            logger.warn("Failed to save task board", java.util.Map.of(
                    "teamId", teamId, "error", e.getMessage() == null ? "io-error" : e.getMessage()));
        }
    }

    long lastUpdateTime(String teamId) {
        validate(teamId);
        return lastUpdateTimes.getOrDefault(teamId, 0L);
    }

    void delete(String teamId) {
        validate(teamId);
        try {
            synchronized (lockFor(teamId)) {
                boards.remove(teamId);
                lastUpdateTimes.remove(teamId);
                Files.deleteIfExists(file(teamId));
            }
        } catch (IOException e) {
            logger.warn("Failed to delete task board", java.util.Map.of(
                    "teamId", teamId, "error", e.getMessage() == null ? "io-error" : e.getMessage()));
        }
    }

    private Path file(String teamId) {
        Path result = teamsDir.resolve(teamId + "-tasks.json").normalize();
        if (!result.startsWith(teamsDir)) {
            throw new IllegalArgumentException("teamId 解析越出团队目录: " + teamId);
        }
        return result;
    }

    private TaskBoard boardFor(String teamId) {
        return boards.computeIfAbsent(teamId, ignored -> TaskBoard.load(file(teamId).toFile()));
    }

    private Object lockFor(String teamId) {
        return lockProvider == null
                ? locks.computeIfAbsent(teamId, ignored -> new Object())
                : lockProvider.apply(teamId);
    }

    private void validate(String teamId) {
        if (!WebUtils.isValidIdentifier(teamId)) {
            throw new IllegalArgumentException("非法 teamId: " + teamId);
        }
    }
}
