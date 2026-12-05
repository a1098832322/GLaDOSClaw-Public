package com.zl.ai.gladosclaw.evolution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Path;
import java.nio.file.Paths;

@Getter
@Setter
/**
 * 普通进化调度器的持久化运行时间（DR-06）。
 *
 * <p>记录上次运行与已登记的下次运行时间，供重启后做有界补偿：停机期间错过的执行
 * 不无限补跑，只在启动后尽快运行一次再恢复固定间隔。文件
 * {@code memory/dreaming/evolution-scheduler-state.json}。</p>
 */
public final class EvolutionSchedulerState {

    private long lastRunAtMs;
    private long nextRunAtMs;
    private String lastStatus = "never_run";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public static Path stateFile(String workspace) {
        return Paths.get(workspace, "memory", "dreaming", "evolution-scheduler-state.json");
    }

    public static EvolutionSchedulerState load(String workspace) {
        EvolutionSchedulerState state = new EvolutionSchedulerState();
        if (workspace == null || workspace.isBlank()) return state;
        try {
            Path file = stateFile(workspace);
            if (!java.nio.file.Files.exists(file)) return state;
            var read = AtomicJsonStore.readVersioned(file, MAPPER, 1, EvolutionSchedulerState.class);
            return read.data() == null ? state : read.data();
        } catch (Exception e) {
            return state;
        }
    }

    public void save(String workspace) {
        if (workspace == null || workspace.isBlank()) return;
        try {
            AtomicJsonStore.writeVersioned(stateFile(workspace), MAPPER, 1, this);
        } catch (Exception ignored) {
            // 状态写失败不影响调度
        }
    }

}
