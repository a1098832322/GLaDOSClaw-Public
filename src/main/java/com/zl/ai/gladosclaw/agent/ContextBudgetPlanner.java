package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Plans a request before it reaches a provider so input plus reserved output fits its window. */
public final class ContextBudgetPlanner {
    private static final int CHARS_PER_TOKEN = 4;
    private static final int IMAGE_TOKEN_ESTIMATE = 2_000;

    private ContextBudgetPlanner() {}

    public static Plan plan(List<Message> messages, int contextWindow, int requestedOutputTokens) {
        int safeWindow = Math.max(1, contextWindow);
        int reservedOutput = Math.min(Math.max(1, requestedOutputTokens), Math.max(1, safeWindow / 2));
        int inputBudget = Math.max(1, safeWindow - reservedOutput);
        List<Message> source = messages == null ? List.of() : messages;
        List<Message> selected = new ArrayList<>();
        int used = 0;

        // The system instruction and newest user turn are mandatory. Older history is retained newest-first.
        for (int index = source.size() - 1; index >= 0; index--) {
            Message message = source.get(index);
            int tokens = estimateTokens(message);
            boolean newest = index == source.size() - 1;
            boolean mandatory = "system".equals(message.getRole()) || newest;
            if (mandatory || selected.isEmpty() || used + tokens <= inputBudget) {
                int remainingBudget = Math.max(0, inputBudget - used);
                if (!newest && mandatory && remainingBudget == 0) continue;
                int messageBudget = mandatory
                        ? Math.max(1, remainingBudget - mandatoryMessagesBefore(source, index))
                        : tokens;
                selected.add(copyForPrompt(message, messageBudget));
                used += estimateTokens(selected.get(selected.size() - 1));
            }
        }
        Collections.reverse(selected);
        return new Plan(List.copyOf(selected), safeWindow, inputBudget, reservedOutput,
                Math.min(used, inputBudget), Math.max(0, source.size() - selected.size()));
    }

    public static int estimateTokens(Message message) {
        if (message == null) return 0;
        int chars = message.getContent() == null ? 0 : message.getContent().length();
        if (message.getToolCalls() != null) chars += message.getToolCalls().toString().length();
        // Images are intentionally budgeted conservatively because providers tokenize vision inputs differently.
        if (message.hasImages()) chars += message.getImages().size() * IMAGE_TOKEN_ESTIMATE;
        return Math.max(1, (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN);
    }

    private static int mandatoryMessagesBefore(List<Message> messages, int currentIndex) {
        int count = 0;
        for (int index = 0; index < currentIndex; index++) {
            if ("system".equals(messages.get(index).getRole())) count++;
        }
        return count;
    }

    private static Message copyForPrompt(Message source, int maxTokens) {
        String content = source.getContent() == null ? "" : source.getContent();
        int maxChars = Math.max(0, maxTokens * CHARS_PER_TOKEN);
        if (content.length() > maxChars) {
            content = content.substring(0, maxChars);
        }
        Message copy = new Message(source.getRole(), content);
        copy.setToolCalls(source.getToolCalls());
        copy.setToolCallId(source.getToolCallId());
        if (source.hasImages()) {
            int textTokens = Math.max(1, (content.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN);
            int imageSlots = Math.max(0, (maxTokens - textTokens) / IMAGE_TOKEN_ESTIMATE);
            if (imageSlots > 0) {
                copy.setImages(source.getImages().subList(0, Math.min(imageSlots, source.getImages().size())));
            }
        }
        return copy;
    }

    public record Plan(List<Message> messages, int contextWindow, int inputBudget,
                       int reservedOutput, int estimatedInputTokens, int droppedMessages) {}
}
