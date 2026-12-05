package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 需求 §5.3 / §8.2.4 / §11：自动化档位可配置、阈值有界，
 * 且不存在任何自动写入档位——非法模式必须 fail-fast 而不是静默放宽。
 */
class DreamingAutomationConfigTest {

    @Test
    void defaultsToShadowWithoutAnyWriteMode() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();

        assertEquals(DreamingConfig.Automation.MODE_SHADOW, automation.getMode());
        assertTrue(automation.shadowEnabled());
        assertEquals(DreamingConfig.Automation.TIER_CONSERVATIVE, automation.getTier());
        assertNull(automation.validate(), "默认值必须合法");
    }

    @Test
    void writeModesAreRejectedAtValidation() {
        // §11：自动晋升写入尚未开放。任何试图开启写入的配置都必须被拒绝
        for (String forbidden : new String[]{"auto", "auto_promote", "apply", "enabled", "write"}) {
            DreamingConfig.Automation automation = new DreamingConfig.Automation();
            automation.setMode(forbidden);

            String error = automation.validate();
            assertNotNull(error, "模式 " + forbidden + " 必须被拒绝");
            assertTrue(error.contains("只支持 off/shadow"), error);
            // 归一化也绝不退化成写入
            assertEquals(DreamingConfig.Automation.MODE_SHADOW, automation.getMode());
            assertFalse(DreamingConfig.Automation.MODE_OFF.equals(automation.getMode())
                    && !"off".equals(forbidden));
        }
    }

    @Test
    void offModeIsAllowedAndDisablesShadow() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        automation.setMode("off");

        assertNull(automation.validate());
        assertEquals(DreamingConfig.Automation.MODE_OFF, automation.getMode());
        assertFalse(automation.shadowEnabled());
    }

    @Test
    void thresholdsAreBoundedPerField() {
        assertNotNull(automationWith(a -> a.setMinScore(0.1)).validate(), "minScore 过低应被拒绝");
        assertNotNull(automationWith(a -> a.setMinScore(1.5)).validate(), "minScore 过高应被拒绝");
        assertNull(automationWith(a -> a.setMinScore(0.35)).validate());
        assertNull(automationWith(a -> a.setMinScore(1.0)).validate());

        assertNotNull(automationWith(a -> a.setMinRecallCount(0)).validate());
        assertNotNull(automationWith(a -> a.setMinRecallCount(51)).validate());
        assertNotNull(automationWith(a -> a.setMinUniqueQueries(0)).validate());
        assertNotNull(automationWith(a -> a.setMinStabilityDays(-1)).validate());
        assertNotNull(automationWith(a -> a.setMinStabilityDays(91)).validate());
        assertNotNull(automationWith(a -> a.setMaxPromotionsPerRun(0)).validate());
        assertNotNull(automationWith(a -> a.setMaxPromotionsPerRun(101)).validate());
        assertNotNull(automationWith(a -> a.setMaxPromotionsPerDay(0)).validate());
        assertNotNull(automationWith(a -> a.setMaxPromotionsPerDay(501)).validate());
        assertNotNull(automationWith(a -> a.setMaxContentChars(10)).validate());
        assertNotNull(automationWith(a -> a.setMaxContentChars(9999)).validate());
    }

    @Test
    void unknownTierIsRejected() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        automation.setTier("aggressive-but-typo");

        String error = automation.validate();
        assertNotNull(error);
        assertTrue(error.contains("conservative/balanced/eager"), error);
        // 归一化到保守档，不会因为拼错而放宽
        assertEquals(DreamingConfig.Automation.TIER_CONSERVATIVE, automation.getTier());
    }

    @Test
    void presetTiersDeriveBoundedThresholds() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();

        automation.applyTier(DreamingConfig.Automation.TIER_BALANCED);
        assertNull(automation.validate());
        assertEquals(0.65, automation.getMinScore());

        automation.applyTier(DreamingConfig.Automation.TIER_EAGER);
        assertNull(automation.validate(), "积极档的阈值仍须在上下界内");
        assertEquals(0.5, automation.getMinScore());
        assertTrue(automation.getMinScore() >= DreamingConfig.Automation.MIN_SCORE_LOWER,
                "积极档不得低于评分下界");

        automation.applyTier(DreamingConfig.Automation.TIER_CONSERVATIVE);
        assertEquals(0.75, automation.getMinScore());
    }

    @Test
    void applyTierNeverChangesMode() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        automation.setMode(DreamingConfig.Automation.MODE_OFF);

        automation.applyTier(DreamingConfig.Automation.TIER_EAGER);

        assertEquals(DreamingConfig.Automation.MODE_OFF, automation.getMode(),
                "换档位不得顺手打开评估");
        assertFalse(automation.shadowEnabled());
    }

    @Test
    void fingerprintPinsThePolicyVersion() {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        String conservative = automation.fingerprint();

        automation.applyTier(DreamingConfig.Automation.TIER_EAGER);
        String eager = automation.fingerprint();
        assertNotEquals(conservative, eager, "换档位必须改变策略版本");

        automation.setMode(DreamingConfig.Automation.MODE_OFF);
        assertNotEquals(eager, automation.fingerprint(), "换模式必须改变策略版本");

        // 同配置必须稳定（审计记录要能按版本聚合）
        assertEquals(automation.fingerprint(), automation.fingerprint());
    }

    @Test
    void automationFingerprintIsIndependentOfDreamingFingerprint() {
        // 自动化阈值不应扰动日记/反思生成物上的 configVersion
        DreamingConfig config = new DreamingConfig();
        String before = config.fingerprint();

        config.getAutomation().applyTier(DreamingConfig.Automation.TIER_EAGER);

        assertEquals(before, config.fingerprint(),
                "自动化档位变化不应改变梦境生成物的配置版本");
    }

    @Test
    void dreamingValidateAggregatesAutomationErrors() {
        DreamingConfig config = new DreamingConfig();
        assertNull(config.validate());

        config.getAutomation().setMode("auto_promote");

        String error = config.validate();
        assertNotNull(error, "DreamingConfig.validate 必须把自动化错误聚合出来");
        assertTrue(error.contains("dreaming.automation.mode"), error);
    }

    private static DreamingConfig.Automation automationWith(
            java.util.function.Consumer<DreamingConfig.Automation> mutator) {
        DreamingConfig.Automation automation = new DreamingConfig.Automation();
        mutator.accept(automation);
        return automation;
    }
}
