package com.zl.ai.gladosclaw.providers.imagetask;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生图任务状态机的终态 / 提交后语义矩阵（需求 §8.2）。
 *
 * <p>钉死这份划分的原因：{@code isTerminal()} 曾用 {@code ordinal()} 比较实现，
 * 一旦有人在枚举中间插入常量就会静默失真；改成显式 switch 后，本测试是防止
 * 它再被改回去的锁。</p>
 */
@DisplayName("ImageTaskState 终态语义")
class ImageTaskStateTest {

    /** 非终态：状态机还在推进。 */
    private static final Set<ImageTaskState> IN_FLIGHT = EnumSet.of(
            ImageTaskState.VALIDATING,
            ImageTaskState.SUBMITTING,
            ImageTaskState.SUBMITTED,
            ImageTaskState.QUEUED,
            ImageTaskState.IN_PROGRESS,
            ImageTaskState.DOWNLOADING,
            ImageTaskState.VALIDATING_IMAGES,
            ImageTaskState.STORED);

    /** 终态：成功或失败，状态机不再推进。 */
    private static final Set<ImageTaskState> TERMINAL = EnumSet.of(
            ImageTaskState.COMPLETED,
            ImageTaskState.SUBMISSION_UNKNOWN,
            ImageTaskState.SUBMIT_FAILED,
            ImageTaskState.PERSISTENCE_FAILED,
            ImageTaskState.POLL_FAILED,
            ImageTaskState.TASK_FAILED,
            ImageTaskState.TIMEOUT,
            ImageTaskState.DOWNLOAD_FAILED,
            ImageTaskState.RESULT_INVALID,
            ImageTaskState.STORAGE_FAILED,
            ImageTaskState.CANCELLED);

    /** 发生在「任务已提交」之后的失败：禁止切换候选模型重提（会重复计费）。 */
    private static final Set<ImageTaskState> AFTER_SUBMISSION = EnumSet.of(
            ImageTaskState.SUBMISSION_UNKNOWN,
            ImageTaskState.PERSISTENCE_FAILED,
            ImageTaskState.POLL_FAILED,
            ImageTaskState.TASK_FAILED,
            ImageTaskState.TIMEOUT,
            ImageTaskState.DOWNLOAD_FAILED,
            ImageTaskState.RESULT_INVALID,
            ImageTaskState.STORAGE_FAILED);

    @Test
    @DisplayName("终态划分覆盖全部状态且互不重叠")
    void terminalPartitionIsTotal() {
        assertEquals(ImageTaskState.values().length, IN_FLIGHT.size() + TERMINAL.size(),
                "新增状态必须同时登记进本测试的划分");
        for (ImageTaskState state : IN_FLIGHT) {
            assertFalse(state.isTerminal(), state + " 不应是终态");
            assertFalse(TERMINAL.contains(state), state + " 不能同属两态");
        }
        for (ImageTaskState state : TERMINAL) {
            assertTrue(state.isTerminal(), state + " 应是终态");
        }
    }

    @Test
    @DisplayName("afterSubmission 只覆盖「已取得任务引用之后」的失败")
    void afterSubmissionIsExact() {
        for (ImageTaskState state : ImageTaskState.values()) {
            assertEquals(AFTER_SUBMISSION.contains(state), state.afterSubmission(),
                    state + " 的 afterSubmission 判定不符");
            if (state.afterSubmission()) {
                assertTrue(state.isTerminal(), state + " 提交后失败必然也是终态");
            }
        }
    }
}
