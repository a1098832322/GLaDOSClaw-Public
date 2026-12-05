package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 受限点路径解析（需求 §6.2）：只允许 $.a.b 形式，数组/通配符/表达式一律拒绝。
 */
@DisplayName("受限 JSON 字段路径解析")
class JsonFieldPathTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void resolvesNestedFields() throws Exception {
        var root = mapper.readTree("{\"result\":{\"data\":[{\"url\":\"https://x/a.png\"}]},\"id\":\"t-1\"}");
        assertEquals("t-1", JsonFieldPath.parse("$.id").textOrNull(root));
        var list = JsonFieldPath.parse("$.result.data").resolve(root);
        assertTrue(list.isArray());
        assertEquals("https://x/a.png",
                JsonFieldPath.parse("$.url").textOrNull(list.get(0)));
    }

    @Test
    void missingNodesReturnNullInsteadOfThrowing() throws Exception {
        var root = mapper.readTree("{\"a\":1}");
        assertNull(JsonFieldPath.parse("$.x.y.z").textOrNull(root));
        // 非对象中间层同样安全返回缺失
        assertNull(JsonFieldPath.parse("$.a.b").textOrNull(root));
        // 非 textual 节点不算文本
        assertNull(JsonFieldPath.parse("$.a").textOrNull(root));
        assertTrue(JsonFieldPath.parse("$.x.y").resolve(root).isMissingNode());
    }

    @Test
    void rejectsNonDollarPrefixedAndExpressionLikePaths() {
        for (String bad : new String[]{
                "id", "", "  ", "$", "$[0]", "$.a[*]", "$.a[-1]", "$.a[]", "$.a[abc]", "$..a",
                "$.a.b(1)", "$['a']", "$.a.b.c.d.e.f.g.h.i", "$.a..b"}) {
            assertThrows(IllegalArgumentException.class, () -> JsonFieldPath.parse(bad),
                    "应拒绝：" + bad);
        }
    }

    @Test
    void resolvesArrayIndexSegments() throws Exception {
        var root = mapper.readTree(
                "{\"output\":{\"choices\":[{\"message\":{\"content\":["
                        + "{\"type\":\"text\",\"text\":\"x\"},{\"type\":\"image\",\"image\":\"u\"}]}}]}}");
        assertEquals("u",
                JsonFieldPath.parse("$.output.choices[0].message.content[1].image").textOrNull(root));
        // 越界下标安全返回缺失
        assertTrue(JsonFieldPath.parse("$.output.choices[9].message").resolve(root).isMissingNode());
    }

    @Test
    void rejectsOverlongPaths() {
        StringBuilder path = new StringBuilder("$");
        for (int i = 0; i < 9; i++) path.append(".field").append(i);
        assertThrows(IllegalArgumentException.class, () -> JsonFieldPath.parse(path.toString()),
                "超过 8 段应拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> JsonFieldPath.parse("$.a".repeat(40)), "超过长度上限应拒绝");
    }

    @Test
    void statusNormalizationIsCaseInsensitive() {
        assertEquals("completed", JsonFieldPath.normalizeStatus(" COMPLETED "));
        assertEquals("", JsonFieldPath.normalizeStatus(null));
    }
}
