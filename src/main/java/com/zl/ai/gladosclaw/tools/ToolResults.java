package com.zl.ai.gladosclaw.tools;

/**
 * 工具结果状态判定。
 *
 * <p>项目里的工具失败统一返回 {@code "错误: …"}（中文），但早期调用方只按英文
 * {@code "Error:"} 前缀判定，导致生图等工具失败时被标成 {@code success=true}——
 * 前端因此把失败渲染成成功卡片、恢复逻辑也无法识别失败。这里给出唯一的判定口径，
 * 调用方不得再自行拼接字符串比较。</p>
 */
public final class ToolResults {

    private ToolResults() {}

    /** 失败前缀（英文 + 中文，含中英文冒号写法）。 */
    private static final String[] FAILURE_PREFIXES = {
            "Error:", "Error：", "错误:", "错误：", "失败:", "失败："
    };

    /**
     * 工具结果是否表示失败。
     *
     * <p>只认"行首即失败前缀"的约定形态，避免把正文中偶然出现的字样误判为失败。</p>
     */
    public static boolean isFailure(String result) {
        if (result == null) return false;
        String trimmed = result.stripLeading();
        for (String prefix : FAILURE_PREFIXES) {
            if (trimmed.startsWith(prefix)) return true;
        }
        return false;
    }

    /** 工具结果是否表示成功（null 视为无结果，不算成功）。 */
    public static boolean isSuccess(String result) {
        return result != null && !isFailure(result);
    }
}
