package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 回归：按执行上下文快照解析上下文窗口时，必须用 (上游模型 id, 提供商) 反查定义。
 *
 * <p>真实故障（2026-09-28）：{@code ProviderManager} 把上游模型 id（如 {@code gpt-6-luna}）
 * 当成 {@code models.definitions} 的键去查，而该表以<b>定义名</b>为键
 * （如 {@code cctq-gpt-6-luna}）。于是必然 miss：每次生成都打一条误导性的
 * "Model not found in ModelsConfig"，并把 {@code contextWindowSource} 标成 fallback，
 * 哪怕窗口数值本身是对的（来自快照）。</p>
 *
 * <p>本测试同时锁定"不能只按上游 id 兜底"：同一个上游 id 可被多个定义复用（provider 不同），
 * 那样会取到不确定的那个定义与它自己的 max_context_size。</p>
 */
@DisplayName("上下文窗口按 (上游模型 id, 提供商) 反查定义")
class ProviderManagerContextWindowTest {

    @TempDir
    Path tempDir;

    /** 测试自己持有 Config：ProviderManager 不暴露它。 */
    private Config config;

    private ProviderManager newManager() {
        config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getAgent().setModel("cctq-gpt-6-luna");
        return new ProviderManager(config, new ContextBuilder(tempDir.toString()), new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                tempDir.toString());
    }

    /** 加一个定义：定义名与上游模型 id 故意不同，且 max_context_size 各不相同。 */
    private void addDefinition(String name, String provider, String upstreamModel, Integer maxContextSize) {
        config.getModels().getDefinitions().put(name,
                new ModelsConfig.ModelDefinition(provider, upstreamModel, maxContextSize));
    }

    private ProviderManager managerWith(ModelSpec... specs) {
        ProviderManager manager = newManager();
        for (ModelSpec spec : specs) {
            addDefinition(spec.name(), spec.provider(), spec.upstream(), spec.maxContext());
        }
        return manager;
    }

    private record ModelSpec(String name, String provider, String upstream, Integer maxContext) {
    }

    @Test
    @DisplayName("定义名与上游 id 不同时，仍能按 (上游 id, 提供商) 命中并标为 configured")
    void resolvesDefinitionWhenNameDiffersFromUpstreamId() {
        ProviderManager manager = managerWith(
                new ModelSpec("cctq-gpt-6-luna", "cctq-gpt", "gpt-6-luna", 1024000));

        ContextWindowInfo info = manager.resolveContextWindowInfoFor("gpt-6-luna", "cctq-gpt");

        assertEquals(1024000, info.tokens(), "必须取到该定义配置的窗口，而不是默认值");
        assertEquals(ContextWindowInfo.Source.CONFIGURED, info.source(),
                "命中配置就该标 configured，而不是 fallback");
    }

    @Test
    @DisplayName("同一上游 id 被多个定义复用时，按提供商取到正确的那一个")
    void disambiguatesByProviderForSharedUpstreamId() {
        ProviderManager manager = managerWith(
                new ModelSpec("cctq-gpt-5.6-luna", "cctq-gpt", "gpt-5.6-luna", 1024000),
                new ModelSpec("gpt-5.6-luna", "RightCode", "gpt-5.6-luna", 200000));

        assertEquals(1024000,
                manager.resolveContextWindowInfoFor("gpt-5.6-luna", "cctq-gpt").tokens(),
                "cctq-gpt 提供商下应取到 cctq 那个定义的窗口");
        assertEquals(200000,
                manager.resolveContextWindowInfoFor("gpt-5.6-luna", "RightCode").tokens(),
                "RightCode 提供商下应取到它自己的窗口——只按上游 id 查会取到不确定的那个");
    }

    @Test
    @DisplayName("没有匹配定义时退回默认值并标 fallback（不误报 configured）")
    void fallsBackWhenNoDefinitionMatches() {
        ProviderManager manager = managerWith(
                new ModelSpec("cctq-gpt-6-luna", "cctq-gpt", "gpt-6-luna", 1024000));

        ContextWindowInfo info = manager.resolveContextWindowInfoFor("gpt-6-luna", "别的提供商");

        assertEquals(AgentConstants.DEFAULT_CONTEXT_WINDOW, info.tokens());
        assertEquals(ContextWindowInfo.Source.FALLBACK, info.source());
    }

    @Test
    @DisplayName("定义存在但 max_context_size 缺失或非正时，标 fallback 而不是 configured")
    void unsetOrNonPositiveContextSizeIsNotReportedAsConfigured() {
        ProviderManager manager = managerWith(
                new ModelSpec("no-size", "p", "upstream-a", null),
                new ModelSpec("zero-size", "p", "upstream-b", 0),
                new ModelSpec("negative-size", "p", "upstream-c", -5));

        for (String upstream : new String[] {"upstream-a", "upstream-b", "upstream-c"}) {
            ContextWindowInfo info = manager.resolveContextWindowInfoFor(upstream, "p");
            assertEquals(AgentConstants.DEFAULT_CONTEXT_WINDOW, info.tokens(), upstream);
            assertEquals(ContextWindowInfo.Source.FALLBACK, info.source(),
                    upstream + "：max_context_size 不可用时不得标成 configured——"
                            + "数值是默认值、来源却是 configured 会误导排查");
        }
    }

    @Test
    @DisplayName("按键查询（原有路径）行为不变")
    void keyBasedLookupStillWorks() {
        ProviderManager manager = managerWith(
                new ModelSpec("cctq-gpt-6-luna", "cctq-gpt", "gpt-6-luna", 1024000));
        config.getAgent().setModel("cctq-gpt-6-luna");

        ContextWindowInfo info = manager.getModelContextWindowInfo();

        assertEquals(1024000, info.tokens());
        assertEquals(ContextWindowInfo.Source.CONFIGURED, info.source());
    }

    @Test
    @DisplayName("空/缺参不抛异常，安全退回默认值")
    void blankInputsDegradeSafely() {
        ProviderManager manager = managerWith();

        assertEquals(ContextWindowInfo.Source.FALLBACK,
                manager.resolveContextWindowInfoFor(null, null).source());
        assertEquals(ContextWindowInfo.Source.FALLBACK,
                manager.resolveContextWindowInfoFor("  ", "p").source());
        assertEquals(ContextWindowInfo.Source.FALLBACK,
                manager.resolveContextWindowInfoFor("m", "").source());
    }
}
