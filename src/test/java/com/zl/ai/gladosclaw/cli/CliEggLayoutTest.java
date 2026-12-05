package com.zl.ai.gladosclaw.cli;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliEggLayoutTest {
    @Test
    void largeWindowUsesReferenceLikeSplitLayout() {
        CliEggLayout layout = CliEggLayout.choose(120, 40);
        assertEquals(CliEggLayout.Mode.STANDARD, layout.mode());
        assertTrue(layout.split());
        assertTrue(layout.canRenderArt());
        assertTrue(layout.dividerX() > 1 && layout.dividerX() < 120);
    }

    @Test
    void thirtyLineWindowUsesCompactLayoutToAvoidInfoArtOverlap() {
        assertEquals(CliEggLayout.Mode.COMPACT, CliEggLayout.choose(120, 30).mode());
    }

    @Test
    void commonWindowUsesCompactLayout() {
        CliEggLayout layout = CliEggLayout.choose(80, 24);
        assertEquals(CliEggLayout.Mode.COMPACT, layout.mode());
        assertTrue(layout.canRenderArt());
    }

    @Test
    void narrowTallWindowUsesStackedLayout() {
        CliEggLayout layout = CliEggLayout.choose(60, 32);
        assertEquals(CliEggLayout.Mode.STACKED, layout.mode());
        assertFalse(layout.split());
        assertTrue(layout.canRenderArt());
    }

    @Test
    void tinyWindowShowsSafeFallback() {
        CliEggLayout layout = CliEggLayout.choose(43, 24);
        assertEquals(CliEggLayout.Mode.TOO_SMALL, layout.mode());
        assertFalse(layout.canRenderArt());
    }
    @Test
    void allTenFramesFitActualRendererWithoutRowOrColumnClipping() {
        int[][] windows = {{80, 24}, {120, 30}, {120, 40}, {104, 34}, {60, 32}, {44, 28}};
        Pattern cursor = Pattern.compile("\\u001b\\[(\\d+);(\\d+)H");
        for (int[] window : windows) {
            CliEggLayout layout = CliEggLayout.choose(window[0], window[1]);
            for (int frame = 0; frame < 10; frame++) {
                String[] art = StillAlivePlayer.cliArt(frame, layout);
                assertEquals(layout.artRows(), art.length);
                assertTrue(layout.artX() > 1);
                assertTrue(layout.artX() + layout.artColumns() - 1 < window[0]);
                assertTrue(layout.artY() >= (layout.split()
                        ? (layout.mode() == CliEggLayout.Mode.STANDARD ? 9 : 6) : 12));
                assertTrue(layout.artY() + art.length - 1 < window[1] - 1);
                String ansi = StillAlivePlayer.renderPreview(window[0], window[1], frame,
                        List.of("First lyric", "Last lyric ".repeat(40)));
                char[][] cells = new char[window[1]][window[0]];
                for (char[] row : cells) java.util.Arrays.fill(row, ' ');
                var matcher = cursor.matcher(ansi);
                while (matcher.find()) {
                    int y = Integer.parseInt(matcher.group(1));
                    int x = Integer.parseInt(matcher.group(2));
                    int next = ansi.indexOf('\u001b', matcher.end());
                    String text = ansi.substring(matcher.end(), next < 0 ? ansi.length() : next);
                    assertTrue(y >= 1 && y <= window[1]);
                    assertTrue(x >= 1 && x + text.length() - 1 <= window[0]);
                    for (int i = 0; i < text.length(); i++) cells[y - 1][x - 1 + i] = text.charAt(i);
                }
                for (int row = 0; row < art.length; row++) {
                    assertEquals(layout.artColumns(), art[row].length());
                    String drawn = new String(cells[layout.artY() + row - 1], layout.artX() - 1, art[row].length());
                    assertEquals(art[row], drawn, layout + " frame=" + frame + " row=" + row);
                    assertTrue(art[row].chars().allMatch(c -> c >= 32 && c <= 126));
                }
                if (layout.mode() == CliEggLayout.Mode.STANDARD)
                    assertArrayEquals(StillAlivePlayer.asciiArt()[frame], art);
            }
        }
    }

    @Test
    void compactArtIsIndependentDistinctAndDefensivelyCopied() {
        CliEggLayout layout = CliEggLayout.choose(80, 24);
        java.util.Set<String> frames = new java.util.HashSet<>();
        for (int i = 0; i < 10; i++) assertTrue(frames.add(String.join("\n", StillAlivePlayer.cliArt(i, layout))));
        String[] changed = StillAlivePlayer.cliArt(0, layout);
        String before = changed[0];
        changed[0] = "bad";
        assertEquals(before, StillAlivePlayer.cliArt(0, layout)[0]);
    }
}
