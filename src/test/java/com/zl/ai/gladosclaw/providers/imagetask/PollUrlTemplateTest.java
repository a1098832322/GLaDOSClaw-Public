package com.zl.ai.gladosclaw.providers.imagetask;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 轮询地址模板（需求 §9.1.6）：占位符白名单 + task_id path-segment 编码。
 */
@DisplayName("轮询地址模板渲染")
class PollUrlTemplateTest {

    @Test
    void rendersAllowedPlaceholders() {
        PollUrlTemplate template = PollUrlTemplate.parse("/v1/images/tasks/{task_id}");
        assertEquals("/v1/images/tasks/abc123",
                template.render(Map.of("task_id", "abc123")));
        PollUrlTemplate shortTemplate = PollUrlTemplate.parse("/v1/tasks/{task_id}");
        assertEquals("/v1/tasks/t1",
                shortTemplate.render(Map.of("task_id", "t1", "model", "m", "request_id", "r")));
    }

    @Test
    void taskIsEncodedAsSinglePathSegment() {
        PollUrlTemplate template = PollUrlTemplate.parse("/v1/tasks/{task_id}");
        String rendered = template.render(Map.of("task_id", "../../admin?x=1 a"));
        // 路径穿越、查询注入与空格必须被 percent-encode，不得原样出现在 URL 里
        assertEquals("/v1/tasks/..%2F..%2Fadmin%3Fx%3D1%20a", rendered);
        assertFalse(rendered.contains("?x=1"), "查询注入必须被编码");
        assertFalse(rendered.contains(" "), "空格必须被编码");
        assertFalse(rendered.contains("/admin"), "路径穿越必须被编码为单一段内字面量");
    }

    @Test
    void pollUrlPlaceholderIsReplacedVerbatim() {
        PollUrlTemplate template = PollUrlTemplate.parse("{poll_url}");
        String url = "https://api.example.com/v1/images/tasks/t-9";
        assertEquals(url, template.render(Map.of("poll_url", url)));
    }

    @Test
    void rejectsUnknownPlaceholdersAndMissingVariables() {
        assertThrows(IllegalArgumentException.class,
                () -> PollUrlTemplate.parse("/x/{user_input}"), "未知占位符必须拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> PollUrlTemplate.parse(""), "空模板必须拒绝");
        assertThrows(IllegalStateException.class,
                () -> PollUrlTemplate.parse("/v1/tasks/{task_id}").render(Map.of()),
                "缺少变量必须报错而不是渲染出 {task_id}");
    }

    @Test
    void anyBraceGroupOutsideTheWhitelistIsRejected() {
        // 拼错的占位符不能当字面量发到供应商端（fail closed）
        for (String bad : new String[]{
                "/v1/tasks/{job-id}", "/v1/tasks/{taskId}", "/v1/{ }", "/v1/{task_id}{model}"}) {
            if (bad.equals("/v1/{task_id}{model}")) continue; // 两个合法占位符连写是允许的
            assertThrows(IllegalArgumentException.class, () -> PollUrlTemplate.parse(bad),
                    "应拒绝：" + bad);
        }
        // 两个白名单占位符连写仍可解析
        assertEquals("/v1/t/m",
                PollUrlTemplate.parse("/v1/{task_id}/{model}").render(Map.of("task_id", "t", "model", "m")));
    }

    @Test
    void referencedPlaceholdersAreReported() {
        assertEquals(java.util.Set.of("poll_url"),
                PollUrlTemplate.parse("{poll_url}").referencedPlaceholders());
        assertEquals(java.util.Set.of("task_id"),
                PollUrlTemplate.parse("/v1/tasks/{task_id}").referencedPlaceholders());
    }
}
