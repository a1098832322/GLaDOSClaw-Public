package com.zl.ai.gladosclaw.harness.select;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.harness.TaskProfile;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM 感知选型器：自然语言 → TaskProfile（LLM 提取），失败回退到启发式。
 */
public class LLMAwareHarnessSelector implements HarnessSelector {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");
    private static final Pattern JSON_PATTERN = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LLMProvider provider;
    private final String model;
    private final RuleBasedHarnessSelector ruleBased;

    public LLMAwareHarnessSelector(LLMProvider provider, String model) {
        this(provider, model, new RuleBasedHarnessSelector());
    }

    public LLMAwareHarnessSelector(LLMProvider provider, String model, RuleBasedHarnessSelector ruleBased) {
        this.provider = provider;
        this.model = model;
        this.ruleBased = ruleBased;
    }

    @Override
    public ArchitectureRecommendation recommend(TaskProfile profile) {
        return ruleBased.recommend(profile);
    }

    @Override
    public TaskProfile parseProfile(String naturalLanguage) {
        if (provider != null) {
            try {
                TaskProfile p = parseWithLLM(naturalLanguage);
                if (p != null) return p;
            } catch (Exception e) {
                logger.warn("LLM profile parsing failed, using heuristic", Map.of("error", e.getMessage()));
            }
        }
        return RuleBasedHarnessSelector.heuristicProfile(naturalLanguage);
    }

    private TaskProfile parseWithLLM(String nl) throws Exception {
        String system = "你是任务特征分析器。将任务描述映射为结构化画像，仅输出 JSON："
                + "{\"complexity\":1-5,\"risk\":1-5,\"feedbackQuality\":1-5,"
                + "\"budgetTokens\":数字或0,\"requiresHumanApproval\":bool,"
                + "\"parallelismOpportunity\":1-5,\"determinismRequired\":1-5}。";
        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", system));
        messages.add(new Message("user", nl));
        LLMResponse resp = provider.chat(messages, Collections.emptyList(), model,
                Map.of("max_tokens", 200, "temperature", 0.2,
                        "_usage_source", "harness", "_usage_origin", "LLMAwareHarnessSelector.parseProfile"));
        if (resp == null || resp.getContent() == null) return null;

        JsonNode node = MAPPER.readTree(extractJson(resp.getContent()));
        TaskProfile p = new TaskProfile().taskDescription(nl);
        p.complexity(node.path("complexity").asInt(3))
         .risk(node.path("risk").asInt(2))
         .feedbackQuality(node.path("feedbackQuality").asInt(3))
         .budgetTokens(node.path("budgetTokens").asLong(0))
         .requiresHumanApproval(node.path("requiresHumanApproval").asBoolean(false))
         .parallelismOpportunity(node.path("parallelismOpportunity").asInt(2))
         .determinismRequired(node.path("determinismRequired").asInt(2));
        logger.info("LLM profile parsed", Map.of("complexity", p.getComplexity(), "risk", p.getRisk()));
        return p;
    }

    private static String extractJson(String text) {
        Matcher m = JSON_PATTERN.matcher(text);
        if (m.find()) return m.group(1).trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) return text.substring(start, end + 1);
        return text;
    }
}
