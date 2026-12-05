package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工具结果状态判定：中英文失败前缀都必须被识别。
 *
 * <p>回归背景：调用方曾只按英文 {@code "Error:"} 判定，导致返回中文 {@code "错误: …"}
 * 的工具（如生图）失败被标成成功。</p>
 */
@DisplayName("工具结果状态判定")
class ToolResultsTest {

    @Test
    @DisplayName("中文与英文失败前缀都判为失败")
    void recognizesBothChineseAndEnglishFailures() {
        assertTrue(ToolResults.isFailure("错误: 生图失败 — 未配置图像模型"));
        assertTrue(ToolResults.isFailure("错误：未找到该文件"));
        assertTrue(ToolResults.isFailure("失败: 上传被拒绝"));
        assertTrue(ToolResults.isFailure("失败：媒体能力不匹配"));
        assertTrue(ToolResults.isFailure("Error: tool authorization denied"));
        assertTrue(ToolResults.isFailure("Error：denied"));
        assertTrue(ToolResults.isFailure("  错误: 前导空白也要识别"));
    }

    @Test
    @DisplayName("正常结果与 null 不判为失败；null 也不算成功")
    void normalResultsAreNotFailures() {
        assertFalse(ToolResults.isFailure("图片已生成：uploads/generated-images/a.png"));
        assertFalse(ToolResults.isFailure("执行完成"));
        assertFalse(ToolResults.isFailure("说明：日志里出现 错误: 字样时只作为文本处理"),
                "正文中间出现的字样不应误判为失败");
        assertFalse(ToolResults.isFailure(null));
        assertTrue(ToolResults.isSuccess("正常结果"));
        assertFalse(ToolResults.isSuccess(null), "无结果不等于成功");
    }
}
