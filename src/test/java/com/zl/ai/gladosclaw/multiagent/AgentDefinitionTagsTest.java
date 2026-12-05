package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 专家标签契约测试（需求 §6.4 高级-标签、阶段五"专家标签和搜索"）。
 *
 * <p>标签存于 {@code metadata.tags}（逗号分隔），归一化规则：
 * 去空白、去重、单标签最长 24 字符、最多 12 个；空列表等于清空。</p>
 */
@DisplayName("专家标签契约测试")
class AgentDefinitionTagsTest {

    @Test
    @DisplayName("标签写入 metadata 并可读回")
    void roundTripTags() {
        AgentDefinition agent = AgentDefinition.builder("sec", "安全专家", "prompt").build();
        agent.setTags(List.of("安全", "审计"));

        assertEquals(List.of("安全", "审计"), agent.getTags());
        assertEquals("安全,审计", agent.getMetadata().get(AgentDefinition.METADATA_TAGS));
    }

    @Test
    @DisplayName("归一化：去空白、去重、超长丢弃、数量截断")
    void normalizesTags() {
        AgentDefinition agent = AgentDefinition.builder("sec", "安全专家", "prompt").build();
        List<String> tags = new ArrayList<>(Arrays.asList(
                "  安全  ", "安全", "", "  ", null,
                "x".repeat(AgentDefinition.MAX_TAG_LENGTH + 1)));
        for (int i = 0; i < 20; i++) tags.add("tag" + i);
        agent.setTags(tags);

        List<String> stored = agent.getTags();
        assertEquals("安全", stored.get(0), "首标签去空白");
        assertEquals(1, stored.stream().filter("安全"::equals).count(), "重复标签只保留一个");
        assertFalse(stored.stream().anyMatch(t -> t.length() > AgentDefinition.MAX_TAG_LENGTH), "超长标签被丢弃");
        assertEquals(AgentDefinition.MAX_TAGS, stored.size(), "数量截断到上限");
    }

    @Test
    @DisplayName("空列表清空标签，无标签时返回空列表而非 null")
    void clearingTags() {
        AgentDefinition agent = AgentDefinition.builder("sec", "安全专家", "prompt").build();
        agent.setTags(List.of("安全"));
        agent.setTags(List.of());

        assertTrue(agent.getTags().isEmpty());
        assertFalse(agent.getMetadata().containsKey(AgentDefinition.METADATA_TAGS));
    }

    @Test
    @DisplayName("标签随 AgentDefinition JSON 持久化")
    void tagsSurviveSerialization() throws Exception {
        AgentDefinition agent = AgentDefinition.builder("sec", "安全专家", "prompt")
                .putMetadata("icon", "🛡")
                .build();
        agent.setTags(List.of("安全", "审计"));

        // 与 AgentRegistry 相同的 mapper 形态（不因未知属性失败）
        ObjectMapper mapper = new ObjectMapper()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        AgentDefinition restored = mapper.readValue(mapper.writeValueAsString(agent), AgentDefinition.class);

        assertEquals(List.of("安全", "审计"), restored.getTags());
        assertEquals("🛡", restored.getMetadata().get("icon"), "其他 metadata 不受影响");
    }
}
