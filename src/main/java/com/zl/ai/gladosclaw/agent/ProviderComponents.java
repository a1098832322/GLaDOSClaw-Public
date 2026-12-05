package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.collaboration.AgentOrchestrator;
import com.zl.ai.gladosclaw.evolution.FeedbackManager;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.evolution.SoulEvolver;
import com.zl.ai.gladosclaw.evolution.UserProfileManager;
import com.zl.ai.gladosclaw.evolution.reflection.*;
import com.zl.ai.gladosclaw.memory.MemoryEvolver;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Provider 切换时一次性创建的组件集合。
 *
 * <p>将 {@link AgentRuntime} 中散落的组件构造逻辑收敛到此处，
 * 使 AgentRuntime 只需持有引用、不再感知各组件的构造细节。
 * 所有字段均为包级可见，仅供 agent 包内部使用。</p>
 */
class ProviderComponents {

    final LLMProvider provider;
    final String model;
    final ReActExecutor reActExecutor;
    final SessionSummarizer summarizer;
    /** 主对话每轮新建的执行器共用的 MidTurn 压缩策略。 */
    final MidTurnCompactor midTurnCompactor;
    final MemoryEvolver memoryEvolver;
    final TokenUsageStore tokenUsageStore;

    /* ---------- 进化组件（可选） ---------- */
    final FeedbackManager feedbackManager;
    final PromptOptimizer promptOptimizer;
    final SoulEvolver soulEvolver;
    final UserProfileManager userProfileManager;

    /* ---------- 协同组件（可选） ---------- */
    final AgentOrchestrator orchestrator;

    /* ---------- Reflection 2.0 组件（可选） ---------- */
    final ToolCallRecorder recorder;
    final ToolCallLogStore logStore;
    final ToolHealthAggregator healthAggregator;
    final FailureDetector failureDetector;
    final PatternMiner patternMiner;
    final ReflectionEngine reflectionEngine;
    final RepairApplier repairApplier;

    private final AtomicInteger activeExecutions = new AtomicInteger();
    private final AtomicBoolean retired = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Runnable onIdle;

    ProviderComponents(
            LLMProvider provider,
            String model,
            ReActExecutor reActExecutor,
            SessionSummarizer summarizer,
            MidTurnCompactor midTurnCompactor,
            MemoryEvolver memoryEvolver,
            TokenUsageStore tokenUsageStore,
            FeedbackManager feedbackManager,
            PromptOptimizer promptOptimizer,
            SoulEvolver soulEvolver,
            UserProfileManager userProfileManager,
            AgentOrchestrator orchestrator,
            ToolCallRecorder recorder,
            ToolCallLogStore logStore,
            ToolHealthAggregator healthAggregator,
            FailureDetector failureDetector,
            PatternMiner patternMiner,
            ReflectionEngine reflectionEngine,
            RepairApplier repairApplier) {
        this.provider = provider;
        this.model = model;
        this.reActExecutor = reActExecutor;
        this.summarizer = summarizer;
        this.midTurnCompactor = midTurnCompactor;
        this.memoryEvolver = memoryEvolver;
        this.tokenUsageStore = tokenUsageStore;
        this.feedbackManager = feedbackManager;
        this.promptOptimizer = promptOptimizer;
        this.soulEvolver = soulEvolver;
        this.userProfileManager = userProfileManager;
        this.orchestrator = orchestrator;
        this.recorder = recorder;
        this.logStore = logStore;
        this.healthAggregator = healthAggregator;
        this.failureDetector = failureDetector;
        this.patternMiner = patternMiner;
        this.reflectionEngine = reflectionEngine;
        this.repairApplier = repairApplier;
    }

    void retainExecution() {
        if (retired.get()) throw new IllegalStateException("Provider generation is retiring");
        activeExecutions.incrementAndGet();
        if (retired.get()) {
            releaseExecution();
            throw new IllegalStateException("Provider generation is retiring");
        }
    }

    void releaseExecution() {
        if (activeExecutions.decrementAndGet() < 0) {
            throw new IllegalStateException("Provider generation released too many times");
        }
        closeWhenIdle();
    }

    void retire(Runnable closeAction) {
        onIdle = closeAction;
        retired.set(true);
        closeWhenIdle();
    }

    boolean markClosed() {
        return closed.compareAndSet(false, true);
    }

    private void closeWhenIdle() {
        Runnable action = onIdle;
        if (retired.get() && activeExecutions.get() == 0 && action != null && markClosed()) {
            action.run();
        }
    }
}
