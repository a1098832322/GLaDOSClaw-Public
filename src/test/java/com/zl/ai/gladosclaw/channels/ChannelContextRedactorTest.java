package com.zl.ai.gladosclaw.channels;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-CH-R02：contextVisibility 闭集与不可逆别名。 */
class ChannelContextRedactorTest {

    @Test
    void defaultAndInvalidValuesResolveToMinimal() {
        assertEquals(ChannelContextRedactor.MINIMAL, ChannelContextRedactor.resolve(null));
        assertEquals(ChannelContextRedactor.MINIMAL, ChannelContextRedactor.resolve(Map.of()));
        assertEquals(ChannelContextRedactor.MINIMAL,
                ChannelContextRedactor.resolve(Map.of("contextVisibility", "minimal")));
        assertEquals(ChannelContextRedactor.FULL,
                ChannelContextRedactor.resolve(Map.of("contextVisibility", "full")));
        // 非法值保守回落 minimal
        assertEquals(ChannelContextRedactor.MINIMAL,
                ChannelContextRedactor.resolve(Map.of("contextVisibility", "everything")));
    }

    @Test
    void aliasIsStableAndIrreversibleAndScopeIsolated() {
        String first = ChannelContextRedactor.alias("telegram", "-100123456789");
        String second = ChannelContextRedactor.alias("telegram", "-100123456789");
        assertEquals(first, second);

        // 不可逆：别名不包含原始 ID 的任何片段
        assertFalse(first.contains("123456789"));
        assertTrue(first.startsWith("id-"));

        // 渠道隔离：同 ID 在不同渠道得到不同别名
        assertNotEquals(first, ChannelContextRedactor.alias("discord", "-100123456789"));

        // 空/空白输入稳定
        assertEquals(ChannelContextRedactor.alias("telegram", ""),
                ChannelContextRedactor.alias("telegram", null));
    }

    @Test
    void minimalRequiresAliasWhileFullKeepsRaw() {
        Map<String, Object> minimal = Map.of("contextVisibility", "minimal");
        Map<String, Object> full = Map.of("contextVisibility", "full");

        assertTrue(ChannelContextRedactor.isMinimal(ChannelContextRedactor.resolve(minimal)));
        assertFalse(ChannelContextRedactor.isMinimal(ChannelContextRedactor.resolve(full)));
    }
}
