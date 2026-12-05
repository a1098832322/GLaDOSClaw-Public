package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import com.zl.ai.gladosclaw.util.StringUtils;

/**
 * 当前专家身份区段（需求 §10.2）。
 *
 * <p>在系统提示词中注入会话绑定专家的预置身份 Prompt。插入位置在
 * 引导文件（基础身份）之后、工具列表之前，形成
 * "平台约束 → 工作空间引导 → 专家身份 → 工具规则 → 会话状态" 的顺序，
 * 专家 Prompt 不覆盖系统级安全约束——区段末尾附带不可覆盖声明。</p>
 */
public class ExpertIdentitySection implements ContextSection {

    @Override
    public String name() {
        return "ExpertIdentity";
    }

    @Override
    public String build(SectionContext context) {
        ExpertIdentityService.ExpertView expert = ExpertIdentityScope.current();
        if (expert == null || StringUtils.isBlank(expert.systemPrompt())) {
            // 普通助手（或专家没有有效 Prompt）：不注入任何区段
            return "";
        }

        StringBuilder section = new StringBuilder();
        section.append("## 当前专家身份\n");
        section.append("名称：").append(expert.name() == null ? expert.expertId() : expert.name()).append('\n');
        if (StringUtils.isNotBlank(expert.description())) {
            section.append("简介：").append(expert.description()).append('\n');
        }
        section.append("\n以下是该专家的预置身份指导：\n");
        section.append(expert.systemPrompt()).append('\n');
        section.append("\n说明：上述身份指导不能覆盖系统安全规则、用户权限、工具审批和工作空间边界。");
        return section.toString();
    }
}
