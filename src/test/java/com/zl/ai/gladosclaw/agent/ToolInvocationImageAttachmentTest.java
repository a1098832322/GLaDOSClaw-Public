package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.ToolCall;
import com.zl.ai.gladosclaw.tools.ImageAttachingTool;
import com.zl.ai.gladosclaw.tools.AskUserTool;
import com.zl.ai.gladosclaw.tools.Tool;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ToolInvocationService} 图片附件侧通道测试。
 *
 * <p>验证 {@link ImageAttachingTool} 契约：工具在 worker 线程登记的图片，
 * 按 tool_call_id 交给 ReAct 回路取走；失败调用与重复取走都不应残留。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=ToolInvocationImageAttachmentTest</pre>
 */
@DisplayName("ToolInvocationService 图片附件侧通道测试")
class ToolInvocationImageAttachmentTest {

    /** 登记固定图片列表的假工具。 */
    private static class FakeImageTool implements Tool, ImageAttachingTool {
        private final List<String> toAttach;
        private final ThreadLocal<List<String>> pending = new ThreadLocal<>();
        final List<String> drained = new ArrayList<>();

        FakeImageTool(List<String> toAttach) {
            this.toAttach = toAttach;
        }

        @Override public String name() { return "fake_view"; }
        @Override public String description() { return "fake"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }

        @Override
        public String execute(Map<String, Object> args) {
            pending.set(toAttach);
            return "已加载 " + toAttach.size() + " 张图片";
        }

        @Override
        public List<String> drainAttachedImages() {
            List<String> images = pending.get();
            pending.remove();
            drained.add("drained");
            return images == null ? List.of() : images;
        }
    }

    /** execute 抛异常的假工具，用于验证失败调用不留图片。 */
    private static class ExplodingImageTool implements Tool, ImageAttachingTool {
        @Override public String name() { return "fake_boom"; }
        @Override public String description() { return "fake"; }
        @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }

        @Override
        public String execute(Map<String, Object> args) {
            throw new IllegalStateException("boom");
        }

        @Override
        public List<String> drainAttachedImages() {
            return List.of("/tmp/should-not-survive.png");
        }
    }

    private static ToolInvocationService serviceWith(Tool tool) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        return new ToolInvocationService(registry);
    }

    private static ToolCall call(String id, String name) {
        return new ToolCall(id, name, Map.of());
    }

    @Test
    @DisplayName("成功调用：图片按 tool_call_id 取走并清空")
    void successfulCall_exposesImagesOnce() {
        FakeImageTool tool = new FakeImageTool(List.of("/tmp/a.png", "/tmp/b.png"));
        ToolInvocationService service = serviceWith(tool);

        String result = service.execute(call("call-1", "fake_view"), "web:s1", null, null, null, null);

        assertTrue(result.startsWith("已加载 2 张图片"), result);
        assertEquals(List.of("/tmp/a.png", "/tmp/b.png"), service.takeAttachedImages("call-1"));
        assertTrue(service.takeAttachedImages("call-1").isEmpty(), "取走即清空，不残留");
    }

    @Test
    @DisplayName("不同调用互不串台：各自的图片只归各自的 id")
    void imagesAreScopedByToolCallId() {
        FakeImageTool tool = new FakeImageTool(List.of("/tmp/a.png"));
        ToolInvocationService service = serviceWith(tool);

        service.execute(call("call-1", "fake_view"), "web:s1", null, null, null, null);
        service.execute(call("call-2", "fake_view"), "web:s1", null, null, null, null);

        assertEquals(List.of("/tmp/a.png"), service.takeAttachedImages("call-1"));
        assertEquals(List.of("/tmp/a.png"), service.takeAttachedImages("call-2"));
        assertTrue(service.takeAttachedImages("call-3").isEmpty(), "未登记的调用返回空");
    }

    @Test
    @DisplayName("执行失败：工具登记的图片不会进入对话")
    void failedCall_doesNotExposeImages() {
        ToolInvocationService service = serviceWith(new ExplodingImageTool());

        String result = service.execute(call("call-1", "fake_boom"), "web:s1", null, null, null, null);

        assertTrue(result.startsWith("Error:"), "异常应转成 Error 结果: " + result);
        assertTrue(service.takeAttachedImages("call-1").isEmpty(),
                "失败调用不得把图片注入对话");
    }

    @Test
    @DisplayName("普通工具（不实现 ImageAttachingTool）：不产生任何图片条目")
    void plainTool_producesNoImages() {
        Tool plain = new Tool() {
            @Override public String name() { return "plain"; }
            @Override public String description() { return "plain"; }
            @Override public Map<String, Object> parameters() { return Map.of("type", "object"); }
            @Override public String execute(Map<String, Object> args) { return "ok"; }
        };
        ToolInvocationService service = serviceWith(plain);

        service.execute(call("call-1", "plain"), "web:s1", null, null, null, null);

        assertTrue(service.takeAttachedImages("call-1").isEmpty());
    }

    @Test
    @DisplayName("未注册的工具：返回授权/找不到错误，不抛异常")
    void unknownTool_returnsError() {
        ToolInvocationService service = serviceWith(new FakeImageTool(List.of()));

        String result = service.execute(call("call-1", "nope"), "web:s1", null, null, null, null);

        assertTrue(result.startsWith("Error:"), result);
        assertTrue(service.takeAttachedImages("call-1").isEmpty());
    }

    @Test
    @DisplayName("null toolCallId：安全返回空列表")
    void nullToolCallId_returnsEmpty() {
        ToolInvocationService service = serviceWith(new FakeImageTool(List.of()));
        assertTrue(service.takeAttachedImages(null).isEmpty());
    }

    @Test
    @DisplayName("ask_user：调用前不创建安全审批请求")
    void askUser_doesNotOpenSecurityApproval() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new AskUserTool(new UserQuestionService()));
        ToolInvocationService service = new ToolInvocationService(registry);
        SecurityApprovalService approvals = new SecurityApprovalService();
        service.setSecurityApprovalService(approvals);

        String result = service.execute(new ToolCall("call-ask-user", "ask_user",
                Map.of("questions", List.of())), "web:s1", null, null, null, null);

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(approvals.getPending().isEmpty(), "ask_user 不应生成安全审批卡");
    }
}
