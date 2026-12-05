package com.zl.ai.gladosclaw.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验 {@code easter-egg} 命令内置 ASCII 图案数据的完整性。
 *
 * <p>这些图案在终端里逐行渲染，任何一行宽度不一致或混入控制字符都会导致画面
 * 错位。本测试把「列宽统一、行数统一、字符集合法、无非法控制字符」锁成回归，
 * 并进一步校验帧元数据（主体包围范围、目标比例、两两不重复），防止后续修改图案
 * 时引入错位或用同一张图案复制六次蒙混。</p>
 */
@DisplayName("easter-egg ASCII 图案数据完整性")
class EasterEggAsciiTest {

    private static final int EXPECTED_FRAMES = 10;
    private static final int EXPECTED_ROWS = 20;

    @Test
    @DisplayName("图案数量与行数符合预期")
    void hasExpectedFrameAndRowCount() {
        String[][] art = StillAlivePlayer.asciiArt();
        assertNotNull(art, "ASCII 数据不应为 null");
        assertEquals(EXPECTED_FRAMES, art.length, "图案数量应保持稳定");

        for (int i = 0; i < art.length; i++) {
            assertNotNull(art[i], "第 " + i + " 张图案不应为 null");
            assertEquals(EXPECTED_ROWS, art[i].length,
                    "第 " + i + " 张图案的行数应统一为 " + EXPECTED_ROWS);
        }
    }

    @Test
    @DisplayName("每一行宽度都统一为 ASCII_COLS")
    void everyRowHasUniformWidth() {
        String[][] art = StillAlivePlayer.asciiArt();
        int cols = StillAlivePlayer.asciiCols();

        for (int i = 0; i < art.length; i++) {
            for (int r = 0; r < art[i].length; r++) {
                String line = art[i][r];
                assertEquals(cols, line.length(),
                        "第 " + i + " 张图案第 " + r + " 行宽度应为 " + cols
                                + "，实际 " + line.length() + "：" + line);
            }
        }
    }

    @Test
    @DisplayName("不包含制表符或换行等控制字符")
    void containsNoControlCharacters() {
        String[][] art = StillAlivePlayer.asciiArt();
        for (int i = 0; i < art.length; i++) {
            for (int r = 0; r < art[i].length; r++) {
                String line = art[i][r];
                for (int c = 0; c < line.length(); c++) {
                    char ch = line.charAt(c);
                    assertFalse(Character.isISOControl(ch),
                            "第 " + i + " 张第 " + r + " 行第 " + c + " 列为非法控制字符: "
                                    + (int) ch);
                }
            }
        }
    }

    @Test
    @DisplayName("只使用可打印 ASCII 字符（含空格）")
    void usesOnlyPrintableAscii() {
        String[][] art = StillAlivePlayer.asciiArt();
        for (int i = 0; i < art.length; i++) {
            for (int r = 0; r < art[i].length; r++) {
                String line = art[i][r];
                for (int c = 0; c < line.length(); c++) {
                    char ch = line.charAt(c);
                    assertTrue(ch == ' ' || (ch >= 0x21 && ch <= 0x7E),
                            "第 " + i + " 张第 " + r + " 行第 " + c + " 列为非 ASCII 字符: " + ch);
                }
            }
        }
    }

    @Test
    @DisplayName("每张图案非空白（至少含一个非空格字符）")
    void eachFrameHasVisibleContent() {
        String[][] art = StillAlivePlayer.asciiArt();
        for (int i = 0; i < art.length; i++) {
            boolean hasContent = false;
            for (String line : art[i]) {
                if (!line.trim().isEmpty()) {
                    hasContent = true;
                    break;
                }
            }
            assertTrue(hasContent, "第 " + i + " 张图案不应为空");
        }
    }

    @Test
    @DisplayName("帧元数据与行数据一致且字段完整")
    void frameMetadataIsConsistent() {
        List<StillAlivePlayer.AsciiFrame> frames = StillAlivePlayer.frames();
        assertEquals(EXPECTED_FRAMES, frames.size(), "帧元数据数量应与图案数量一致");

        Set<Integer> ids = new HashSet<>();
        for (StillAlivePlayer.AsciiFrame frame : frames) {
            assertTrue(ids.add(frame.getId()), "帧 id 应唯一：" + frame.getId());
            assertNotNull(frame.getName(), "帧名不应为 null");
            assertFalse(frame.getName().isBlank(), "帧名不应为空");
            assertNotNull(frame.description(), "辨识目标不应为 null");
            assertFalse(frame.description().isBlank(), "辨识目标不应为空");
            assertEquals(EXPECTED_ROWS, frame.rows(), "帧行数应为 20");
            assertEquals(StillAlivePlayer.asciiCols(), frame.cols(), "帧列数应为 40");

            // inkBounds 必须与实际字符计算一致（深拷贝后内容也不变）。
            int[] ink = frame.inkBounds();
            assertNotNull(ink, "inkBounds 不应为 null");
            assertEquals(4, ink.length, "inkBounds 应为 [minRow,minCol,maxRow,maxCol]");
            assertArrayEquals(recomputeInkBounds(frame.lines()), ink,
                    "第 " + frame.getId() + " 帧 inkBounds 与实际字符计算不一致");
        }
    }

    @Test
    @DisplayName("十帧两两不重复，不能是同一图案复制多次")
    void framesArePairwiseDistinct() {
        List<StillAlivePlayer.AsciiFrame> frames = StillAlivePlayer.frames();
        for (int i = 0; i < frames.size(); i++) {
            for (int j = i + 1; j < frames.size(); j++) {
                String sigI = String.join("\n", frames.get(i).lines());
                String sigJ = String.join("\n", frames.get(j).lines());
                assertFalse(sigI.equals(sigJ),
                        "第 " + i + " 帧与第 " + j + " 帧内容重复");
            }
        }
    }

    @Test
    @DisplayName("每帧主体比例落入各自目标带（字符格宽:高 = 1:2）")
    void eachFrameAspectFallsInTargetBand() {
        for (StillAlivePlayer.AsciiFrame frame : StillAlivePlayer.frames()) {
            int[] ink = frame.inkBounds();
            int inkRows = ink[2] - ink[0] + 1;
            int inkCols = ink[3] - ink[1] + 1;
            // 主体估算比例 = (inkCols × cw) / (inkRows × lh)，cw:lh = 1:2。
            double aspect = inkCols / (inkRows * 2.0);
            double target = frame.targetAspectRatio();
            double tol = frame.aspectTolerance();
            assertTrue(aspect >= target - tol && aspect <= target + tol,
                    "第 " + frame.getId() + " 帧（" + frame.getName() + "）主体比例 "
                            + String.format("%.3f", aspect) + " 应落在 "
                            + String.format("%.3f", target) + " ± " + String.format("%.3f", tol));
        }
    }

    private static int[] recomputeInkBounds(String[] lines) {
        int minR = Integer.MAX_VALUE;
        int minC = Integer.MAX_VALUE;
        int maxR = -1;
        int maxC = -1;
        for (int r = 0; r < lines.length; r++) {
            for (int c = 0; c < lines[r].length(); c++) {
                if (lines[r].charAt(c) != ' ') {
                    minR = Math.min(minR, r);
                    maxR = Math.max(maxR, r);
                    minC = Math.min(minC, c);
                    maxC = Math.max(maxC, c);
                }
            }
        }
        return new int[]{minR, minC, maxR, maxC};
    }

    private static void assertArrayEquals(int[] expected, int[] actual, String message) {
        assertEquals(expected.length, actual.length, message + "（长度不一致）");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], message + "（第 " + i + " 位不一致）");
        }
    }
}
