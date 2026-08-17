package com.zl.ai.gladosclaw.harness;

import com.zl.ai.gladosclaw.harness.microkernel.ApprovalGateway;
import com.zl.ai.gladosclaw.harness.select.ArchitectureRecommendation;
import com.zl.ai.gladosclaw.harness.select.HarnessSelector;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Harness 门面：选型 → 实例化 → 执行，是"入口选型 + 路由"的核心。
 *
 * <p>组件从 {@link Supplier}{@code <HarnessComponents>} 按次解析（LLM Provider 启动后才可用）。
 */
public class HarnessService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final Supplier<HarnessComponents> componentsSupplier;
    private final HarnessSelector selector;
    private final HarnessFactory factory = new HarnessFactory();
    private final Map<String, HarnessExecution> executions = new ConcurrentHashMap<>();
    private final Map<String, ApprovalGateway> approvalRegistry = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(1);

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "harness-exec");
        t.setDaemon(true);
        return t;
    });

    public HarnessService(Supplier<HarnessComponents> componentsSupplier, HarnessSelector selector) {
        this.componentsSupplier = componentsSupplier;
        this.selector = selector;
    }

    // ---- 选型 ----

    public ArchitectureRecommendation select(TaskProfile profile) {
        return selector.recommend(profile);
    }

    public ArchitectureRecommendation select(String naturalLanguage) {
        TaskProfile p = selector.parseProfile(naturalLanguage);
        return selector.recommend(p);
    }

    public List<ArchitectureType> architectures() {
        return Arrays.asList(ArchitectureType.values());
    }

    // ---- 执行（异步提交 + 轮询） ----

    public HarnessExecution submit(HarnessContext context) {
        ArchitectureRecommendation rec = resolve(context);
        HarnessComponents components = componentsSupplier.get();
        HarnessConfig config = buildConfig(rec, context, components);
        Harness harness = factory.instantiate(rec.getType(), config, components);
        String id = "h-" + seq.getAndIncrement() + "-" + (System.currentTimeMillis() % 100000);
        HarnessExecution exec = new HarnessExecution(id, harness, context);
        executions.put(id, exec);
        exec.start(executor);
        logger.info("Harness submitted", Map.of("executionId", id, "type", rec.getType().name(),
                "confidence", rec.getConfidence()));
        return exec;
    }

    /** 同步执行（阻塞到完成；MULTI_AGENT 立即返回"已提交"）。供 Tool/CLI 使用。 */
    public HarnessResult executeSync(HarnessContext context) {
        ArchitectureRecommendation rec = resolve(context);
        HarnessComponents components = componentsSupplier.get();
        HarnessConfig config = buildConfig(rec, context, components);
        Harness harness = factory.instantiate(rec.getType(), config, components);
        try {
            HarnessResult result = harness.execute(context);
            logger.info("Harness sync executed", Map.of("type", rec.getType().name(),
                    "status", result.getStatus().name()));
            return result;
        } catch (HarnessException e) {
            return HarnessResult.failed(null, e.getMessage());
        }
    }

    // ---- 状态 / 中止 ----

    public HarnessStatus status(String executionId) {
        HarnessExecution exec = executions.get(executionId);
        return exec != null ? exec.getStatus() : null;
    }

    public boolean abort(String executionId) {
        HarnessExecution exec = executions.get(executionId);
        if (exec != null) {
            exec.abort();
            return true;
        }
        return false;
    }

    public HarnessExecution getExecution(String executionId) {
        return executions.get(executionId);
    }

    public Map<String, HarnessExecution> getExecutions() { return executions; }

    // ---- 微内核审批 ----

    /** 解析微内核待审批项（Web 端点调用） */
    public boolean approve(String executionId, String approvalId, boolean approved) {
        ApprovalGateway gateway = approvalRegistry.get(executionId);
        return gateway != null && gateway.resolveApproval(approvalId, approved);
    }

    public Map<String, ApprovalGateway> getApprovalRegistry() { return approvalRegistry; }

    // ---- 内部 ----

    private ArchitectureRecommendation resolve(HarnessContext context) {
        Object typeParam = context.getParameters().get("type");
        if (typeParam != null) {
            ArchitectureType type = ArchitectureType.valueOf(String.valueOf(typeParam).trim().toUpperCase());
            return new ArchitectureRecommendation(type, 1.0, "显式指定架构");
        }
        if (context.getProfile() != null) {
            return selector.recommend(context.getProfile());
        }
        TaskProfile p = selector.parseProfile(context.getGoal());
        context.setProfile(p);
        return selector.recommend(p);
    }

    private HarnessConfig buildConfig(ArchitectureRecommendation rec, HarnessContext context,
                                      HarnessComponents components) {
        HarnessConfig config = HarnessConfig.of(rec.getType())
                .model(components.model())
                .providerName(components.provider() != null ? components.provider().getName() : null)
                .workspace(components.workspace())
                .maxIterations(components.maxIterations())
                .maxTokens(components.maxTokens())
                .streamCallback(context.getStreamCallback());
        if (rec.getSuggestedParameters() != null) {
            rec.getSuggestedParameters().forEach(config::param);
        }
        context.getParameters().forEach(config::param);
        if (context.getTokenBudget() > 0) config.param("budgetTokens", context.getTokenBudget());
        if (context.getApprovalCallback() != null) config.param("hasApprovalCallback", true);
        config.param("approvalRegistry", approvalRegistry); // 微内核审批网关注册表
        return config;
    }
}
