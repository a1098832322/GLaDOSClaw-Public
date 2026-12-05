package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.evolution.SoulEvolver;
import com.zl.ai.gladosclaw.evolution.UserProfileManager;
import com.zl.ai.gladosclaw.evolution.reflection.FailureDetector;
import com.zl.ai.gladosclaw.evolution.reflection.ReflectionEngine;
import com.zl.ai.gladosclaw.evolution.reflection.RepairApplier;
import com.zl.ai.gladosclaw.evolution.reflection.ToolCallLogStore;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进化/梦境后台任务持有的当前 Provider 代租约（DR-01）。
 *
 * <p>获取时 {@link ProviderComponents#retainExecution()} 使该代 provider 在租约
 * 释放前不会被热更新关闭；释放时 {@link ProviderComponents#releaseExecution()}，
 * 若代已退役且无其他执行，触发真正的资源关闭。比 {@link ProviderExecution}
 * 轻量：不构造 ReActExecutor，仅保留组件快照。</p>
 */
final class EvolutionLease implements AutoCloseable {

    private final ProviderComponents components;
    private final AtomicBoolean closed = new AtomicBoolean();

    EvolutionLease(ProviderComponents components) {
        this.components = components;
    }

    LLMProvider provider() {
        return components.provider;
    }

    String model() {
        return components.model;
    }

    MemoryEvolver memoryEvolver() {
        return components.memoryEvolver;
    }

    SoulEvolver soulEvolver() {
        return components.soulEvolver;
    }

    UserProfileManager userProfileManager() {
        return components.userProfileManager;
    }

    FeedbackManager feedbackManager() {
        return components.feedbackManager;
    }

    PromptOptimizer promptOptimizer() {
        return components.promptOptimizer;
    }

    AgentOrchestrator orchestrator() {
        return components.orchestrator;
    }

    ReflectionEngine reflectionEngine() {
        return components.reflectionEngine;
    }

    FailureDetector failureDetector() {
        return components.failureDetector;
    }

    ToolCallLogStore logStore() {
        return components.logStore;
    }

    RepairApplier repairApplier() {
        return components.repairApplier;
    }

    TokenUsageStore tokenUsageStore() {
        return components.tokenUsageStore;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            components.releaseExecution();
        }
    }
}
