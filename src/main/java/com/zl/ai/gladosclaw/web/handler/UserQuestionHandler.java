package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.UserQuestionService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Web API：把 Agent 的问询（{@code ask_user}）投递给控制台弹窗并收回作答。
 *
 * <p>与 {@link SecurityApprovalHandler} 同构：GET 列出待作答问询，POST 提交作答。
 * 之所以沿用轮询而不是新增 SSE 事件类型：控制台已有的安全审批就是这么做的，
 * 复用同一套节奏可以避免再引入一条需要处理断线重连的事件流。</p>
 *
 * <p>返回体带上 {@code originSessionKey} / {@code isDelegated} / {@code teamId} / {@code askedBy}，
 * 供前端标注"这一问来自哪个团队任务、由谁发起"，从而把问询呈现在发起人面前。</p>
 */
@RequiredArgsConstructor
public final class UserQuestionHandler {

    private final Config config;
    private final SecurityMiddleware security;
    private final UserQuestionService questions;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String cors = config.getGateway().getCorsOrigin();

        if (WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())
                && WebUtils.API_AGENT_QUESTIONS.equals(path)) {
            WebUtils.sendJson(exchange, 200, buildListResponse(), cors);
            return;
        }

        if (WebUtils.HTTP_METHOD_POST.equals(exchange.getRequestMethod())
                && path.startsWith(WebUtils.API_AGENT_QUESTIONS + "/")) {
            String id = path.substring((WebUtils.API_AGENT_QUESTIONS + "/").length());
            if (id.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("缺少问询 id"), cors);
                return;
            }
            JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
            JsonNode answerNode = body == null ? null : body.get("answer");
            JsonNode questionIndexNode = body == null ? null : body.get("questionIndex");
            if (questionIndexNode != null && questionIndexNode.canConvertToInt()) {
                UserQuestionService.Answer answer = parseAnswer(answerNode);
                UserQuestionService.AnswerProgress progress = questions.answerQuestion(
                        id, questionIndexNode.intValue(), answer);
                ObjectNode response = WebUtils.MAPPER.createObjectNode();
                response.put("accepted", progress.accepted());
                response.put("completed", progress.completed());
                response.put("currentIndex", progress.currentIndex());
                response.put("totalQuestions", progress.totalQuestions());
                if (!progress.accepted()) {
                    WebUtils.sendJson(exchange, 409, response, cors);
                    return;
                }
                WebUtils.sendJson(exchange, 200, response, cors);
                return;
            }
            List<UserQuestionService.Answer> answers = parseAnswers(body);
            boolean ok = answers == null
                    ? questions.cancel(id)
                    : questions.answer(id, answers);
            WebUtils.sendJson(exchange, ok ? 200 : 404,
                    ok ? WebUtils.successJson("作答已提交") : WebUtils.errorJson("问询不存在或已失效"), cors);
            return;
        }

        WebUtils.sendNotFound(exchange, cors);
    }

    private ObjectNode buildListResponse() {
        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (UserQuestionService.PendingQuestion pending : questions.getPending()) {
            ObjectNode node = result.addObject();
            node.put("id", pending.id);
            node.put("sessionKey", pending.sessionKey);
            node.put("originSessionKey", pending.originSessionKey);
            node.put("teamId", pending.teamId);
            node.put("askedBy", pending.askedBy);
            node.put("delegated", pending.isDelegated());
            node.put("createdAt", pending.createdAt);
            node.put("expiresAt", pending.expiresAt);
            node.put("currentIndex", pending.currentQuestionIndex());
            node.put("totalQuestions", pending.questions.size());
            ArrayNode questionNodes = node.putArray("questions");
            for (UserQuestionService.Question question : pending.questions) {
                ObjectNode questionNode = questionNodes.addObject();
                questionNode.put("header", question.header());
                questionNode.put("question", question.question());
                questionNode.put("multiSelect", question.multiSelect());
                ArrayNode optionNodes = questionNode.putArray("options");
                for (UserQuestionService.Option option : question.options()) {
                    ObjectNode optionNode = optionNodes.addObject();
                    optionNode.put("label", option.label());
                    optionNode.put("description", option.description());
                }
            }
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("questions", result);
        return response;
    }

    /**
     * 解析作答体。
     *
     * @return 作答列表；{@code null} 表示用户取消/关闭了弹窗
     */
    private static List<UserQuestionService.Answer> parseAnswers(JsonNode body) {
        if (body == null) return null;
        JsonNode raw = body.path("answers");
        if (raw.isMissingNode() || raw.isNull()) {
            return null;
        }
        if (!raw.isArray()) {
            return List.of();
        }
        List<UserQuestionService.Answer> answers = new ArrayList<>(raw.size());
        for (JsonNode item : raw) {
            answers.add(parseAnswer(item));
        }
        return answers;
    }

    private static UserQuestionService.Answer parseAnswer(JsonNode item) {
        List<String> selected = new ArrayList<>();
        if (item != null) {
            JsonNode selectedNode = item.path("selected");
            if (selectedNode.isArray()) {
                for (JsonNode value : selectedNode) {
                    String text = value.asText("");
                    if (!text.isBlank()) selected.add(text);
                }
            }
        }
        String other = item == null ? "" : item.path("other").asText("");
        return new UserQuestionService.Answer(selected, other);
    }
}
