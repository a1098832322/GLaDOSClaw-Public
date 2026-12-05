package com.zl.ai.gladosclaw.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回归锁定原项目百分之一秒时间轴到歌曲相对毫秒轴的换算与事件语义。 */
@DisplayName("Still Alive 歌词时间轴与歌曲时钟对齐")
class StillAliveTimelineTest {

    @Test
    @DisplayName("第一句歌词在音乐起播后约 200ms 出现")
    void firstLyricStartsShortlyAfterMusic() {
        StillAlivePlayer.TimelineCue first = StillAlivePlayer.timeline().get(0);
        assertEquals("This was a triumph.", first.getText());
        assertEquals(200, first.getTimeMs());
    }

    @Test
    @DisplayName("时间轴尾部覆盖整首约 176 秒歌曲，而非 18.5 秒")
    void timelineCoversFullTrackDuration() {
        List<StillAlivePlayer.TimelineCue> cues = StillAlivePlayer.timeline();
        int endMs = cues.get(cues.size() - 1).getTimeMs();
        assertEquals(177_900, endMs);
        assertTrue(endMs > 170_000 && endMs < 180_000,
                "时间轴尾部应与约 176 秒音频匹配，实际 " + endMs + "ms");
    }

    @Test
    @DisplayName("歌曲相对时间轴不为负且按时间递增")
    void timelineIsNonNegativeAndOrdered() {
        int previous = -1;
        for (StillAlivePlayer.TimelineCue cue : StillAlivePlayer.timeline()) {
            assertTrue(cue.getTimeMs() >= 0, "cue 时间不应为负数");
            assertTrue(cue.getTimeMs() >= previous,
                    "时间轴必须有序：" + previous + " -> " + cue.getTimeMs());
            previous = cue.getTimeMs();
        }
    }

    @Test
    @DisplayName("mode 与显式事件类型一一对应")
    void modeMapsToExplicitType() {
        for (StillAlivePlayer.TimelineCue cue : StillAlivePlayer.timeline()) {
            assertEquals(StillAlivePlayer.CueType.ofMode(cue.getMode()), cue.getType(),
                    "cue 的 type 应与 mode 对应");
        }
    }

    @Test
    @DisplayName("末条唯一为 END，且其前无 END")
    void lastCueIsUniqueEnd() {
        List<StillAlivePlayer.TimelineCue> cues = StillAlivePlayer.timeline();
        StillAlivePlayer.TimelineCue last = cues.get(cues.size() - 1);
        assertEquals(StillAlivePlayer.CueType.END, last.getType(), "末条应为 END");
        for (int i = 0; i < cues.size() - 1; i++) {
            assertTrue(cues.get(i).getType() != StillAlivePlayer.CueType.END,
                    "END 之前不应再出现 END");
        }
    }

    @Test
    @DisplayName("清歌词事件只清歌词，不带清帧语义；切帧事件携带有效帧索引")
    void clearLyricsAndFrameSemantics() {
        for (StillAlivePlayer.TimelineCue cue : StillAlivePlayer.timeline()) {
            if (cue.getType() == StillAlivePlayer.CueType.CLEAR_LYRICS) {
                // CLEAR_LYRICS 的 text 为空，绝不携带帧索引，语义只清歌词。
                assertTrue(cue.getText().isEmpty(),
                        "CLEAR_LYRICS 不应携带文本/帧索引");
            }
            if (cue.getType() == StillAlivePlayer.CueType.FRAME) {
                int idx = Integer.parseInt(cue.getText().trim());
                assertTrue(idx >= 0 && idx < StillAlivePlayer.frames().size(),
                        "FRAME 事件帧索引越界: " + idx);
            }
        }
    }

    @Test
    @DisplayName("结尾不残留清屏事件，最终歌词 STILL ALIVE 得以保留")
    void endKeepsFinalLyric() {
        List<StillAlivePlayer.TimelineCue> cues = StillAlivePlayer.timeline();
        int endIdx = cues.size() - 1;
        // 最后一条歌词（END 之前）应为 STILL ALIVE，而不是被清屏事件抹掉。
        assertTrue(cues.get(endIdx - 1).getType() == StillAlivePlayer.CueType.LYRIC_LINE
                        || cues.get(endIdx - 1).getType() == StillAlivePlayer.CueType.LYRIC_CONTINUE,
                "END 之前应为歌词事件");
        assertEquals("STILL ALIVE", cues.get(endIdx - 1).getText());
    }

    @Test
    @DisplayName("数据声明版本号与时间基准")
    void dataDeclaresSchemaAndClockBasis() {
        assertTrue(StillAlivePlayer.schemaVersion() >= 1, "schemaVersion 应已声明");
        assertEquals("audio-relative-ms", StillAlivePlayer.clockBasis(),
                "时间基准应声明为 audio-relative-ms");
        assertNotNull(StillAlivePlayer.trackProfile(), "trackProfile 不应为 null");
    }
}
