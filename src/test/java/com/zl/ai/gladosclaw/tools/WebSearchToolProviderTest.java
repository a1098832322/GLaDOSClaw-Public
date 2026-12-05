package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor;
import com.zl.ai.gladosclaw.webtools.WebSearchProvider;
import com.zl.ai.gladosclaw.webtools.WebSearchResponse;
import com.zl.ai.gladosclaw.webtools.WebSearchResult;
import com.zl.ai.gladosclaw.webtools.WebToolException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSearchToolProviderTest {

    @Test
    void descriptionIsGeneratedFromCapabilities() {
        FakeProvider provider = new FakeProvider();
        WebSearchTool tool = new WebSearchTool(() -> provider);

        String description = tool.description();

        assertTrue(description.contains("Fake 搜索"), description);
        assertTrue(description.contains("搜索网络获取当前信息"), description);
        assertTrue(description.contains("site:github.com"), description);
        assertTrue(description.contains("限定站点"), description);
        assertTrue(description.contains("needContent"), description);
        // supportsDate=false 时绝不能出现日期相关说明
        assertFalse(description.contains("日期"), description);
    }

    @Test
    void parametersIncludeExtraArgumentsAndProviderMaxCount() {
        FakeProvider provider = new FakeProvider();
        WebSearchTool tool = new WebSearchTool(() -> provider);

        Map<String, Object> parameters = tool.parameters();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) parameters.get("properties");

        assertTrue(properties.containsKey("query"));
        assertTrue(properties.containsKey("count"));
        assertTrue(properties.containsKey("needContent"));

        @SuppressWarnings("unchecked")
        Map<String, Object> count = (Map<String, Object>) properties.get("count");
        assertEquals(1, count.get("minimum"));
        assertEquals(20, count.get("maximum"));

        @SuppressWarnings("unchecked")
        Map<String, Object> needContent =
                (Map<String, Object>) properties.get("needContent");
        assertEquals("boolean", needContent.get("type"));
        assertEquals(false, needContent.get("default"));
        assertEquals("是否返回正文", needContent.get("description"));

        assertArrayEquals(new String[]{"query"}, (String[]) parameters.get("required"));
    }

    @Test
    void schemaIncludesEnumAndRequiredExtraArguments() {
        FakeProvider provider = new FakeProvider();
        IntegrationDescriptor.ArgumentSpec mode =
                FakeProvider.stringArgument("mode", "检索模式", "quick", "quick", "deep");
        mode.setRequired(true);
        IntegrationDescriptor.ArgumentSpec internal =
                FakeProvider.stringArgument("internal", "仅内部使用", "x");
        internal.setExpose(false);
        internal.setRequired(true);
        provider.extraArguments = List.of(mode, internal);
        WebSearchTool tool = new WebSearchTool(() -> provider);

        Map<String, Object> parameters = tool.parameters();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) parameters.get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> modeProperty =
                (Map<String, Object>) properties.get("mode");

        assertEquals(List.of("quick", "deep"), modeProperty.get("enum"));
        assertArrayEquals(new String[]{"query", "mode"},
                (String[]) parameters.get("required"),
                "必填的暴露参数必须进入 required");
        assertFalse(properties.containsKey("internal"), "expose=false 不应暴露");
    }

    @Test
    void descriptionMentionsNeedContentOnlyWhenExposed() {
        FakeProvider provider = new FakeProvider();
        WebSearchTool tool = new WebSearchTool(() -> provider);
        assertTrue(tool.description().contains("needContent"));

        provider.extraArguments = List.of();
        assertFalse(tool.description().contains("needContent"),
                "未暴露 needContent 时说明中不得出现该参数");
    }

    @Test
    void executePassesArgumentsAndFormatsResults() throws Exception {
        FakeProvider provider = new FakeProvider();
        provider.results = List.of(new WebSearchResult(
                "标题", "https://example.com", "摘要", "长摘要", "正文",
                "示例站点", "2026-01-01", "高", 1.5));
        WebSearchTool tool = new WebSearchTool(() -> provider);

        String result = tool.execute(Map.of(
                "query", "测试查询", "count", 2, "needContent", true));

        assertEquals("测试查询", provider.lastQuery);
        assertEquals(2, provider.lastCount);
        assertEquals(true, provider.lastExtra.get("needContent"));

        assertTrue(result.startsWith("搜索结果: 测试查询"), result);
        assertTrue(result.contains("1. 标题"), result);
        assertTrue(result.contains("https://example.com"), result);
        assertTrue(result.contains("摘要"), result);
        assertTrue(result.contains("来源: 示例站点"), result);
        assertTrue(result.contains("日期: 2026-01-01"), result);
        assertTrue(result.contains("权威度: 高"), result);
    }

    @Test
    void absentCountIsPassedAsZeroSoProviderDefaultApplies() throws Exception {
        FakeProvider provider = new FakeProvider();
        WebSearchTool tool = new WebSearchTool(() -> provider);

        tool.execute(Map.of("query", "q"));

        assertEquals(0, provider.lastCount);
    }

    @Test
    void emptyResultsReturnReadableMessage() throws Exception {
        FakeProvider provider = new FakeProvider();
        provider.results = List.of();
        WebSearchTool tool = new WebSearchTool(() -> provider);

        assertEquals("未找到匹配结果", tool.execute(Map.of("query", "q")));
    }

    @Test
    void nullProviderReturnsReadableError() throws Exception {
        WebSearchTool tool = new WebSearchTool(() -> null);

        assertEquals("错误: 未配置网络搜索提供方",
                tool.execute(Map.of("query", "q")));
    }

    @Test
    void providerExceptionIsConvertedToErrorText() throws Exception {
        FakeProvider provider = new FakeProvider();
        provider.failure = new WebToolException("搜索 API 返回状态 500");
        WebSearchTool tool = new WebSearchTool(() -> provider);

        assertEquals("错误: 搜索 API 返回状态 500",
                tool.execute(Map.of("query", "q")));
    }

    @Test
    void legacyConstructorStillUsesBraveProvider() {
        WebSearchTool tool = new WebSearchTool("brave-key", 4);

        assertInstanceOf(WebSearchTool.class, tool);
        assertTrue(tool.description().contains("Brave 搜索"), tool.description());
        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) tool.parameters().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> count = (Map<String, Object>) properties.get("count");
        assertEquals(10, count.get("maximum"));
    }

    // ------------------------------------------------------------------
    // 假提供方
    // ------------------------------------------------------------------

    private static final class FakeProvider implements WebSearchProvider {
        private final IntegrationDescriptor.CapabilitiesSpec capabilities =
                buildCapabilities();
        private List<IntegrationDescriptor.ArgumentSpec> extraArguments =
                List.of(booleanArgument("needContent", "是否返回正文", false));
        private List<WebSearchResult> results = List.of();
        private WebToolException failure;
        private String lastQuery;
        private int lastCount;
        private Map<String, Object> lastExtra = Map.of();

        @Override
        public String id() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "Fake 搜索";
        }

        @Override
        public IntegrationDescriptor.CapabilitiesSpec capabilities() {
            return capabilities;
        }

        @Override
        public List<IntegrationDescriptor.ArgumentSpec> extraArguments() {
            return extraArguments;
        }

        @Override
        public int defaultCount() {
            return 5;
        }

        @Override
        public WebSearchResponse search(String query, int count, Map<String, Object> extra)
                throws WebToolException {
            lastQuery = query;
            lastCount = count;
            lastExtra = new LinkedHashMap<>(extra);
            if (failure != null) {
                throw failure;
            }
            return new WebSearchResponse(query, results, id());
        }

        private static IntegrationDescriptor.CapabilitiesSpec buildCapabilities() {
            IntegrationDescriptor.CapabilitiesSpec capabilities =
                    new IntegrationDescriptor.CapabilitiesSpec();
            capabilities.setMaxCount(20);
            capabilities.setSupportsDate(false);
            capabilities.setSupportsContent(true);
            IntegrationDescriptor.QuerySyntaxSpec syntax =
                    new IntegrationDescriptor.QuerySyntaxSpec();
            syntax.setMode(IntegrationDescriptor.QuerySyntaxSpec.Mode.PASS_THROUGH);
            IntegrationDescriptor.QuerySyntaxSpec.Operator operator =
                    new IntegrationDescriptor.QuerySyntaxSpec.Operator();
            operator.setOp("site");
            operator.setUsage("site:github.com");
            operator.setDesc("限定站点");
            syntax.setOperators(new ArrayList<>(List.of(operator)));
            capabilities.setQuerySyntax(syntax);
            return capabilities;
        }

        private static IntegrationDescriptor.ArgumentSpec booleanArgument(
                String name, String description, Object defaultValue) {
            IntegrationDescriptor.ArgumentSpec argument =
                    new IntegrationDescriptor.ArgumentSpec();
            argument.setName(name);
            argument.setType("boolean");
            argument.setDescription(description);
            argument.setDefaultValue(defaultValue);
            return argument;
        }

        private static IntegrationDescriptor.ArgumentSpec stringArgument(
                String name, String description, String defaultValue, String... enumValues) {
            IntegrationDescriptor.ArgumentSpec argument =
                    new IntegrationDescriptor.ArgumentSpec();
            argument.setName(name);
            argument.setType("string");
            argument.setDescription(description);
            argument.setDefaultValue(defaultValue);
            argument.setEnumValues(List.of(enumValues));
            return argument;
        }
    }
}
