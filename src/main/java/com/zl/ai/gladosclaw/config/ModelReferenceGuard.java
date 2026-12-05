package com.zl.ai.gladosclaw.config;

import java.util.ArrayList;
import java.util.List;

/**
 * 配置里指向具体模型的引用清单（V-01 扩展）。
 *
 * <p>删除 Provider 会连带删除它名下的所有模型定义，删除模型也会直接抹掉定义；
 * 只要配置里还有字段按名字指向它们，保存后就会留下“悬挂模型名”——运行时
 * 取不到定义、界面上选不中、日志里只显示一个已经不存在的名字。因此这两条
 * 删除路径都必须先把所有引用列全，再决定是否放行。</p>
 *
 * <p>本类只负责“列出引用”，不负责拒绝或改写配置：调用方（ProvidersHandler /
 * ModelsHandler）按自己的错误契约返回 400，且必须保证拒绝时配置零副作用。</p>
 *
 * <p>引用范围：主对话、子 Agent、识图、安全审计 AI、梦境、梦境 Lane 2 召回。
 * 判定口径统一为“字段非空即算引用”，与主对话/子 Agent/识图既有行为一致；
 * 置空字段即可解除占用，错误信息里会带上字段路径。</p>
 */
public final class ModelReferenceGuard {

    private ModelReferenceGuard() {
    }

    /**
     * 一条模型引用。
     *
     * @param field     配置字段路径，用于告诉用户改哪里
     * @param label     面向用户的中文用途说明
     * @param modelName 被引用的模型名（可能为空）
     */
    public record Reference(String field, String label, String modelName) {

        /** 面向用户的展示文本，形如 {@code 安全审计 AI 模型（security.auditAi.model）：gpt-4o}。 */
        public String describe() {
            return label + "（" + field + "）：" + modelName;
        }
    }

    /** 列出配置里所有非空的模型引用，顺序固定，便于测试与稳定输出。 */
    public static List<Reference> allReferences(Config config) {
        List<Reference> references = new ArrayList<>();
        if (config == null) return references;
        AgentConfig agent = config.getAgent();
        references.add(new Reference("agent.model", "主对话模型", agent.getModel()));
        references.add(new Reference("agent.subagentModel", "子 Agent 模型", agent.getSubagentModel()));
        references.add(new Reference("agent.visionModel", "识图模型", agent.getVisionModel()));
        AgentSecurityConfig.AuditAiConfig auditAi = agent.getSecurity().getAuditAi();
        references.add(new Reference("security.auditAi.model", "安全审计 AI 模型", auditAi.getModel()));
        DreamingConfig dreaming = config.getDreaming();
        references.add(new Reference("dreaming.model", "梦境模型", dreaming.getModel()));
        references.add(new Reference("dreaming.lane2.model", "梦境 Lane 2 召回模型",
                dreaming.getLane2().getModel()));
        DesktopModelRoutingConfig routing = agent.getDesktopModelRouting();
        if (routing.getPrimaryModel() != null && !routing.getPrimaryModel().isBlank()) {
            references.add(new Reference("agent.desktopModelRouting.primaryModel", "自动路由主模型",
                    routing.getPrimaryModel()));
        }
        List<String> fallbackModels = routing.getFallbackModels();
        for (int i = 0; i < fallbackModels.size(); i++) {
            String model = fallbackModels.get(i);
            if (DesktopModelRoutingConfig.AUTO.equals(model)) continue;
            references.add(new Reference("agent.desktopModelRouting.fallbackModels[" + i + "]",
                    "自动路由备选模型", model));
        }
        references.removeIf(reference -> reference.modelName() == null || reference.modelName().isBlank());
        return references;
    }

    /**
     * 列出仍在使用指定 Provider 的引用。
     *
     * <p>只有“该模型已登记，且登记的 provider 正是待删 Provider”才算占用；
     * 配置里写了一个从未登记的模型名时，删 Provider 不会让情况变坏。</p>
     */
    public static List<Reference> referencesToProvider(Config config, String providerName) {
        List<Reference> references = new ArrayList<>();
        if (config == null || providerName == null || providerName.isBlank()) return references;
        for (Reference reference : allReferences(config)) {
            ModelsConfig.ModelDefinition definition =
                    config.getModels().getDefinitions().get(reference.modelName());
            if (definition != null && providerName.equals(definition.getProvider())) {
                references.add(reference);
            }
        }
        return references;
    }

    /**
     * 列出仍在使用指定模型的引用。
     *
     * <p>按模型名精确比对：删除模型不需要知道它属于哪个 Provider。</p>
     */
    public static List<Reference> referencesToModel(Config config, String modelName) {
        List<Reference> references = new ArrayList<>();
        if (config == null || modelName == null || modelName.isBlank()) return references;
        for (Reference reference : allReferences(config)) {
            if (modelName.equals(reference.modelName())) {
                references.add(reference);
            }
        }
        return references;
    }

    /** 把引用列表拼成一行可读的“用途：模型名”，用于错误信息。 */
    public static String describeAll(List<Reference> references) {
        List<String> parts = new ArrayList<>();
        for (Reference reference : references) {
            parts.add(reference.label() + "：" + reference.modelName());
        }
        return String.join("、", parts);
    }

    /** 列出需要用户修改的配置字段路径，用于错误信息里给出可执行指引。 */
    public static String fieldsOf(List<Reference> references) {
        List<String> fields = new ArrayList<>();
        for (Reference reference : references) {
            fields.add(reference.field());
        }
        return String.join("、", fields);
    }
}
