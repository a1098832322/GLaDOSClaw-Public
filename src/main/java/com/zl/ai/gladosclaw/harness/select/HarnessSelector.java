package com.zl.ai.gladosclaw.harness.select;

import com.zl.ai.gladosclaw.harness.TaskProfile;

/**
 * 智能选型器接口。
 */
public interface HarnessSelector {

    /** 根据结构化画像推荐架构 */
    ArchitectureRecommendation recommend(TaskProfile profile);

    /** 解析自然语言描述为结构化画像（LLM 实现；fallback 用启发式） */
    TaskProfile parseProfile(String naturalLanguage);
}
