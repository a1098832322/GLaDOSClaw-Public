package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.tools.WebFetchTool;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BuiltinFetchProvider} 的 maxChars 回退契约。
 *
 * <p>工具层只在显式传参时携带 maxChars（未指定为 0）；Provider 负责把 0
 * 解释为「使用配置上限」。</p>
 */
class BuiltinFetchProviderTest {

    private static final String RESPONSE =
            "{\"url\":\"https://example.com\",\"status\":200,"
                    + "\"extractor\":\"text\",\"truncated\":false,"
                    + "\"length\":5,\"text\":\"hello\"}";

    @Test
    void configuredMaxCharsIsUsedWhenCallerPassesZero() throws Exception {
        WebFetchTool tool = mockTool();
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1234);
        injectTool(provider, tool);

        WebFetchResult result = provider.fetch("https://example.com", 0);

        verify(tool).fetchJson("https://example.com", 1234);
        assertEquals("hello", result.text());
    }

    @Test
    void explicitMaxCharsOverridesConfiguredValue() throws Exception {
        WebFetchTool tool = mockTool();
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1234);
        injectTool(provider, tool);

        provider.fetch("https://example.com", 42);

        verify(tool).fetchJson("https://example.com", 42);
    }

    private static WebFetchTool mockTool() throws Exception {
        WebFetchTool tool = mock(WebFetchTool.class);
        when(tool.fetchJson(anyString(), anyInt())).thenReturn(RESPONSE);
        return tool;
    }

    private static void injectTool(BuiltinFetchProvider provider, WebFetchTool tool)
            throws Exception {
        Field field = BuiltinFetchProvider.class.getDeclaredField("tool");
        field.setAccessible(true);
        field.set(provider, tool);
    }
}
