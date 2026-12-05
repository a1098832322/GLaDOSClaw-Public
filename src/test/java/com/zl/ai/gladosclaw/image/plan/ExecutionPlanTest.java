package com.zl.ai.gladosclaw.image.plan;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 执行计划与费用三态（需求 §4.1 / §8.4）。
 *
 * <p>这组断言锁住两条产品约束：</p>
 * <ul>
 *   <li><b>计划指纹只由「将被执行的内容」决定</b>——模型、协议、参数、输入、费用。
 *       taskId、创建时刻、授权 ID 都不参与，因此同一份计划每次算出的 hash 相同；
 *       而参数或配置一变 hash 必变，旧授权随之失效（杜绝「拿旧确认跑新参数」）。</li>
 *   <li><b>未知 ≠ 0</b>——费用未知时 amount 必须是 null，展示文案里不得出现 ¥0。</li>
 * </ul>
 */
@DisplayName("ExecutionPlan / PlanAuthorization / CostQuote")
class ExecutionPlanTest {

    private static final String PROMPT = "一只戴墨镜的柴犬";

    @Test
    void adapterDefaultsOptionsAndPinnedVersionParticipateInAuthorization() {
        var definition = definition();
        var catalog = new com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog(new ModelsConfig());
        var binding = catalog.bind("builtin-openai_images", "generate", "image");
        com.zl.ai.gladosclaw.providers.media.MediaAdapterModels.apply(definition, binding);
        var quote = CostQuote.unknown("未计算");
        var base = ExecutionPlanFactory.create("a", request(), "bound", definition, quote);
        var defaults = request(); defaults.setOptions(java.util.Map.of("count", 1));
        assertEquals(base.planHash(), ExecutionPlanFactory.create("b", defaults, "bound", definition, quote).planHash());
        defaults.setOptions(java.util.Map.of("count", 2));
        var changed = ExecutionPlanFactory.create("c", defaults, "bound", definition, quote);
        assertEquals(2, changed.parameters().get("n"));
        assertNotEquals(base.planHash(), changed.planHash());
        definition.getMediaAdapter().getSnapshot().setVersion("2.0.0");
        assertNotEquals(base.planHash(), ExecutionPlanFactory.create("d", request(), "bound", definition, quote).planHash());
    }

    private static ModelsConfig.ModelDefinition definition() {
        ModelsConfig.ModelDefinition definition =
                new ModelsConfig.ModelDefinition("volcengine", "doubao-seedream-5-0", null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(List.of("t2i", "i2i"));
        definition.setImageProtocol(ImageGenerationProtocol.VOLC_SEEDREAM);
        definition.setCostPerImage(0.02);
        return definition;
    }

    private static ImageGenerationRequest request() {
        return new ImageGenerationRequest(PROMPT);
    }

    private static ExecutionPlan plan(ImageGenerationRequest request) {
        return ExecutionPlanFactory.create("img-1", request, "seedream-5.0", definition(),
                CostQuote.estimate(0.04, "单价 ¥0.02 × 2 张"));
    }

    @Nested
    @DisplayName("计划指纹")
    class PlanHash {

        @Test
        @DisplayName("同一份计划重复计算得到同一指纹；taskId/时刻/授权 ID 不参与")
        void stableAcrossIrrelevantFields() {
            ImageGenerationRequest request = request();
            ExecutionPlan first = plan(request);
            ExecutionPlan second = plan(request);
            assertEquals(first.planHash(), second.planHash());

            ExecutionPlan otherTask = ExecutionPlanFactory.create("img-999", request, "seedream-5.0",
                    definition(), CostQuote.estimate(0.04, "单价 ¥0.02 × 2 张"));
            assertEquals(first.planHash(), otherTask.planHash(),
                    "taskId 每次调用都不同，不能参与指纹（否则重试时无法比对）");

            ExecutionPlan authorized = first.withAuthorization("auth-1");
            assertEquals(first.planHash(), authorized.planHash(), "授权 ID 不改变计划内容");
            assertEquals("auth-1", authorized.authorizationId());
            assertNull(first.authorizationId());
        }

        @Test
        @DisplayName("参数、输入图、费用任一变化都会改变指纹")
        void sensitiveToExecutedContent() {
            String base = plan(request()).planHash();

            ImageGenerationRequest withCount = request();
            withCount.setCount(3);
            assertNotEquals(base, plan(withCount).planHash(), "张数变化必须使旧授权失效");

            ImageGenerationRequest withSize = request();
            withSize.setSize("1024x1024");
            assertNotEquals(base, plan(withSize).planHash());

            ImageGenerationRequest withSeed = request();
            withSeed.setSeed(42L);
            assertNotEquals(base, plan(withSeed).planHash(), "AI 透传的模型参数同样受保护");

            ImageGenerationRequest withReference = request();
            withReference.setReferenceImages(List.of(
                    ImageGenerationRequest.ImageInput.fromBase64("image/png", "iVBORw0KGgo=")));
            assertNotEquals(base, plan(withReference).planHash(), "换参考图必须使旧授权失效");

            ExecutionPlan cheaper = ExecutionPlanFactory.create("img-1", request(), "seedream-5.0",
                    definition(), CostQuote.estimate(0.01, "促销价"));
            assertNotEquals(base, cheaper.planHash(), "费用口径变化也要重新确认");
        }

        @Test
        @DisplayName("计划只描述「要做什么」：不含凭据、base64 与本地绝对路径")
        void descriptorIsNotReversible() {
            ImageGenerationRequest request = request();
            String secret = "sk-super-secret-key";
            request.setReferenceImages(List.of(
                    ImageGenerationRequest.ImageInput.fromBase64("image/png", "iVBORw0KGgoAAAANSUhEUg==")));
            request.setMaskImage(ImageGenerationRequest.ImageInput.fromUrl(
                    "https://img.example.com/private/" + secret + ".png"));
            ExecutionPlan plan = plan(request);

            String canonical = plan.canonicalJson();
            assertFalse(canonical.contains(secret), "URL 只能留指纹，不能带原文");
            assertFalse(canonical.contains("iVBORw0KGgo"), "base64 不得进入计划");
            assertFalse(plan.describe().contains(secret));
            // 描述符仍然可区分不同输入（指纹长度固定，不含可还原内容）
            assertEquals(2, plan.inputImageRefs().size());
            assertTrue(plan.inputImageRefs().get(0).startsWith("reference[0]:image/png/"));
            assertTrue(plan.inputImageRefs().get(1).startsWith("mask:image/png/url/"));
        }

        @Test
        @DisplayName("选不到模型时不给计划（由调用方以 INVALID_REQUEST 失败）")
        void nullWhenNoModel() {
            assertNull(ExecutionPlanFactory.create("img-1", request(), null, null, null));
            assertNull(ExecutionPlanFactory.create("img-1", request(), "", definition(), null));
            assertNull(ExecutionPlanFactory.create("img-1", request(), "seedream-5.0", null, null));
        }
    }

    @Nested
    @DisplayName("授权凭据")
    class Authorization {

        @Test
        @DisplayName("覆盖判定：指纹一致且费用已确认才有效")
        void coversOnlyMatchingPlan() {
            ImageGenerationRequest request = request();
            ExecutionPlan frozen = plan(request);
            PlanAuthorization authorization = PlanAuthorization.forPlan(
                    frozen, PlanAuthorization.Source.DIRECT_UI, true, "alice");

            assertTrue(authorization.covers(frozen));
            assertEquals("授权有效", authorization.rejectionReason(frozen));

            // 配置变化 → 新计划指纹不同 → 旧授权失效，必须重新确认
            ImageGenerationRequest changed = request();
            changed.setCount(2);
            ExecutionPlan modified = plan(changed);
            assertFalse(authorization.covers(modified));
            assertTrue(authorization.rejectionReason(modified).contains("计划已变化"));

            // 费用未确认的凭据不覆盖任何计划（安全放行 ≠ 用户同意花钱）
            PlanAuthorization unconfirmed = PlanAuthorization.forPlan(
                    frozen, PlanAuthorization.Source.TOOL_APPROVAL, false, "alice");
            assertFalse(unconfirmed.covers(frozen));
            assertEquals("费用未确认", unconfirmed.rejectionReason(frozen));
        }
    }

    @Nested
    @DisplayName("费用三态")
    class Quote {

        @Test
        @DisplayName("未知报价不得携带金额，展示文案也不是 ¥0")
        void unknownIsNeverZero() {
            CostQuote unknown = CostQuote.unknown("模型未配置单价");
            assertNull(unknown.amount());
            assertFalse(unknown.isKnown());
            assertEquals("费用未知（模型未配置单价）", unknown.display());
            assertFalse(unknown.display().contains("0"));

            assertThrows(IllegalArgumentException.class,
                    () -> new CostQuote(CostQuote.Kind.UNKNOWN, 0.0, CostQuote.CURRENCY_CNY,
                            null, "不该被允许"));
        }

        @Test
        @DisplayName("确定预估携带非负金额；负数与缺金额都被拒绝")
        void estimateRequiresAmount() {
            CostQuote quote = CostQuote.estimate(0.04, "单价 ¥0.02 × 2 张");
            assertTrue(quote.isKnown());
            assertEquals(0.04, quote.amount());
            assertTrue(quote.display().startsWith("预估 ¥0.04"));
            assertThrows(IllegalArgumentException.class, () -> CostQuote.estimate(-1, "负价"));
            assertThrows(IllegalArgumentException.class,
                    () -> new CostQuote(CostQuote.Kind.CONFIRMED_ESTIMATE, null,
                            CostQuote.CURRENCY_CNY, "没有金额", null));
        }
    }
}
