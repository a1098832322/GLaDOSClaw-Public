package com.zl.ai.gladosclaw.cli;

/** 终端彩蛋布局：只计算区域，不持有播放状态。 */
public final class CliEggLayout {
    public enum Mode { STANDARD, COMPACT, STACKED, TOO_SMALL }

    private final int columns;
    private final int rows;
    private final Mode mode;
    private final int dividerX;
    private final int leftWidth;
    private final int rightX;
    private final int rightWidth;
    private final int artColumns;
    private final int artRows;

    private CliEggLayout(int columns, int rows, Mode mode, int dividerX, int leftWidth,
                         int rightX, int rightWidth, int artColumns, int artRows) {
        this.columns = columns;
        this.rows = rows;
        this.mode = mode;
        this.dividerX = dividerX;
        this.leftWidth = leftWidth;
        this.rightX = rightX;
        this.rightWidth = rightWidth;
        this.artColumns = artColumns;
        this.artRows = artRows;
    }

    /**
     * 按实际可用行列选择布局。字符画不横向拉伸，尺寸不足时切换布局而不是硬裁半幅图。
     */
    public static CliEggLayout choose(int columns, int rows) {
        int cols = Math.max(1, columns);
        int lines = Math.max(1, rows);
        if (cols >= 104 && lines >= 34) {
            return split(cols, lines, Mode.STANDARD, 40, 20);
        }
        if (cols >= 80 && lines >= 24) {
            return split(cols, lines, Mode.COMPACT, 32, 12);
        }
        if (cols >= 44 && lines >= 28) {
            return new CliEggLayout(cols, lines, Mode.STACKED, -1, cols - 2,
                    1, cols - 2, 32, 12);
        }
        return new CliEggLayout(cols, lines, Mode.TOO_SMALL, -1, cols - 2,
                1, cols - 2, 0, 0);
    }

    private static CliEggLayout split(int columns, int rows, Mode mode,
                                      int artColumns, int artRows) {
        int inner = Math.max(2, columns - 2);
        int left = Math.max(1, (inner - 1) / 2);
        int divider = 1 + left;
        int rightX = divider + 1;
        int right = Math.max(1, columns - 1 - rightX);
        return new CliEggLayout(columns, rows, mode, divider, left, rightX, right,
                artColumns, artRows);
    }

    public int columns() { return columns; }
    public int rows() { return rows; }
    public Mode mode() { return mode; }
    public boolean split() { return mode == Mode.STANDARD || mode == Mode.COMPACT; }
    public int dividerX() { return dividerX; }
    public int leftWidth() { return leftWidth; }
    public int rightX() { return rightX; }
    public int rightWidth() { return rightWidth; }
    public int artColumns() { return artColumns; }
    public int artRows() { return artRows; }

    /** 图案在完整保留内容的前提下居中，底部另留提示行与边框。 */
    public int artX() {
        return split() ? rightX + 1 + Math.max(0, (rightWidth - artColumns) / 2)
                : 2 + Math.max(0, (columns - 2 - artColumns) / 2);
    }

    public int artY() { return rows - artRows - 2; }

    public int lyricWidth() {
        return Math.max(1, split() ? leftWidth - 2 : columns - 4);
    }

    public boolean canRenderArt() {
        return artColumns > 0 && artRows > 0;
    }

    @Override
    public String toString() {
        return "CliEggLayout{" + mode + " " + columns + "x" + rows + "}";
    }
}
