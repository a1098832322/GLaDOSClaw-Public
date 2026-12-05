package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V-01 扩展：删除 Provider / 模型前的引用清单必须覆盖全部配置字段。
 *
 * <p>回归的是“悬挂模型名”：删掉 Provider 或模型后，配置里还留着一个指向它的
 * 字段，运行时取不到定义、界面上选不中。审计 AI、梦境与梦境 Lane 2 此前不在
 * 保护范围内，这里逐字段钉死。</p>
 */
class ModelReferenceGuardTest {

    private static Config configWith(String provider, String modelName) {
        Config config = Config.defaultConfig();
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider(provider);
        definition.setModel("upstream-" + modelName);
        config.getModels().getDefinitions().put(modelName, definition);
        return config;
    }

    private static void clearAllReferences(Config config) {
        AgentConfig agent = config.getAgent();
        agent.setModel("");
        agent.setSubagentModel("");
        agent.setVisionModel("");
        agent.getSecurity().getAuditAi().setModel("");
        config.getDreaming().setModel("");
        config.getDreaming().getLane2().setModel("");
    }

    @Test
    void defaultConfigHasNoModelReferences() {
        Config config = Config.defaultConfig();
        // 全新安装不预置任何 Provider/模型，主对话模型也留空：
        // 审计 AI、梦境、Lane 2 同样一律留空，避免用户没做任何配置时删除保护误伤。
        assertTrue(ModelReferenceGuard.allReferences(config).isEmpty());
        assertTrue(config.getAgent().getModel().isBlank());
        assertTrue(config.getAgent().getSecurity().getAuditAi().getModel().isBlank());
        assertTrue(config.getDreaming().getModel().isBlank());
        assertTrue(config.getDreaming().getLane2().getModel().isBlank());
    }

    @Test
    void auditAiReferenceBlocksModelDeletion() {
        Config config = configWith("openai", "audit-model");
        clearAllReferences(config);
        config.getAgent().getSecurity().getAuditAi().setEnabled(true);
        config.getAgent().getSecurity().getAuditAi().setModel("audit-model");

        List<ModelReferenceGuard.Reference> references =
                ModelReferenceGuard.referencesToModel(config, "audit-model");

        assertEquals(1, references.size());
        assertEquals("security.auditAi.model", references.get(0).field());
        assertEquals("安全审计 AI 模型", references.get(0).label());
        assertTrue(ModelReferenceGuard.describeAll(references).contains("audit-model"));
    }

    @Test
    void auditAiReferenceIsProtectedEvenWhenDisabledButStillSelected() {
        Config config = configWith("openai", "audit-model");
        clearAllReferences(config);
        // 关闭但字段仍留着模型名：删除模型同样会留下悬挂引用，因此仍须拦截。
        config.getAgent().getSecurity().getAuditAi().setEnabled(false);
        config.getAgent().getSecurity().getAuditAi().setModel("audit-model");

        assertEquals(1, ModelReferenceGuard.referencesToModel(config, "audit-model").size());
    }

    @Test
    void dreamingAndLane2ReferencesBlockModelDeletion() {
        Config config = configWith("openai", "dream-model");
        clearAllReferences(config);
        config.getDreaming().setModel("dream-model");

        List<ModelReferenceGuard.Reference> dreaming =
                ModelReferenceGuard.referencesToModel(config, "dream-model");
        assertEquals(1, dreaming.size());
        assertEquals("dreaming.model", dreaming.get(0).field());

        config.getDreaming().setModel("");
        config.getDreaming().getLane2().setModel("dream-model");
        List<ModelReferenceGuard.Reference> lane2 =
                ModelReferenceGuard.referencesToModel(config, "dream-model");
        assertEquals(1, lane2.size());
        assertEquals("dreaming.lane2.model", lane2.get(0).field());
    }

    @Test
    void providerDeletionSeesAuditAiAndDreamingReferences() {
        Config config = configWith("openai", "shared-model");
        clearAllReferences(config);
        config.getAgent().getSecurity().getAuditAi().setEnabled(true);
        config.getAgent().getSecurity().getAuditAi().setModel("shared-model");
        config.getDreaming().setModel("shared-model");

        List<ModelReferenceGuard.Reference> references =
                ModelReferenceGuard.referencesToProvider(config, "openai");

        assertEquals(2, references.size());
        assertEquals(List.of("security.auditAi.model", "dreaming.model"),
                references.stream().map(ModelReferenceGuard.Reference::field).toList());
        assertEquals("security.auditAi.model、dreaming.model",
                ModelReferenceGuard.fieldsOf(references));
    }

    @Test
    void providerDeletionIgnoresReferencesToOtherProviders() {
        Config config = configWith("openai", "openai-model");
        clearAllReferences(config);
        config.getDreaming().setModel("openai-model");

        assertTrue(ModelReferenceGuard.referencesToProvider(config, "anthropic").isEmpty(),
                "待删 Provider 不是该模型的登记 Provider 时不应拦截");
        assertEquals(1, ModelReferenceGuard.referencesToProvider(config, "openai").size());
    }

    @Test
    void providerDeletionIgnoresUnregisteredModelNames() {
        Config config = Config.defaultConfig();
        clearAllReferences(config);
        // 配置里写了一个从未登记的模型名：删除 Provider 不会让它变得更坏。
        config.getDreaming().setModel("never-registered");

        assertTrue(ModelReferenceGuard.referencesToProvider(config, "openai").isEmpty());
    }

    @Test
    void blankReferencesAreNotCounted() {
        Config config = configWith("openai", "some-model");
        clearAllReferences(config);
        config.getAgent().setModel("   ");

        assertTrue(ModelReferenceGuard.allReferences(config).isEmpty(),
                "空白字段等于未设置，不应算作引用");
    }

    @Test
    void mainSubagentAndVisionKeepTheirExistingProtection() {
        Config config = configWith("openai", "m");
        clearAllReferences(config);
        config.getAgent().setModel("m");
        config.getAgent().setSubagentModel("m");
        config.getAgent().setVisionModel("m");

        List<ModelReferenceGuard.Reference> references =
                ModelReferenceGuard.referencesToProvider(config, "openai");

        assertEquals(List.of("agent.model", "agent.subagentModel", "agent.visionModel"),
                references.stream().map(ModelReferenceGuard.Reference::field).toList());
        assertFalse(ModelReferenceGuard.describeAll(references).isBlank());
    }

    @Test
    void nullConfigAndNullNamesAreSafe() {
        assertTrue(ModelReferenceGuard.allReferences(null).isEmpty());
        assertTrue(ModelReferenceGuard.referencesToProvider(Config.defaultConfig(), null).isEmpty());
        assertTrue(ModelReferenceGuard.referencesToProvider(null, "openai").isEmpty());
        assertTrue(ModelReferenceGuard.referencesToModel(Config.defaultConfig(), "  ").isEmpty());
    }
}
