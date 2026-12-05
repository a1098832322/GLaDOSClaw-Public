package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** DR-01：进化粗约——运行期间热重载不关闭在用 Provider。 */
class ProviderManagerLeaseTest {

    @TempDir Path tempDir;

    private ProviderManager newManager() {
        Config config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getAgent().setModel("test-model");
        config.getAgent().setProvider("test");
        return new ProviderManager(config, new ContextBuilder(tempDir.toString()), new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                tempDir.toString());
    }

    @Test
    void leaseIsNullWhenProviderNotConfigured() {
        assertNull(newManager().acquireEvolutionLease());
    }

    @Test
    void leasePinsCurrentGenerationAndDefersCloseUntilRelease() throws Exception {
        ProviderManager manager = newManager();
        CloseTrackingProvider first = new CloseTrackingProvider("first");
        manager.setProvider(first);

        EvolutionLease lease = manager.acquireEvolutionLease();
        assertNotNull(lease);
        assertSame(first, lease.provider());

        // 热重载发生在任务执行期间：旧 Provider 不得被关闭
        CloseTrackingProvider second = new CloseTrackingProvider("second");
        manager.setProvider(second);
        assertFalse(first.closed.get(),
                "leased provider must stay open while the evolution run holds the lease");
        assertSame(second, manager.getProvider());

        // 释放粗约后旧代才允许关闭
        lease.close();
        assertTrue(awaitClosed(first), "leased provider must close after the lease is released");
    }

    @Test
    void leaseCloseIsIdempotent() {
        ProviderManager manager = newManager();
        manager.setProvider(new CloseTrackingProvider("only"));
        EvolutionLease lease = manager.acquireEvolutionLease();
        lease.close();
        lease.close(); // must not throw
    }

    private static boolean awaitClosed(CloseTrackingProvider provider) throws InterruptedException {
        for (int i = 0; i < 200 && !provider.closed.get(); i++) {
            Thread.sleep(10);
        }
        return provider.closed.get();
    }

    /** 可关闭的测试 Provider。 */
    private static final class CloseTrackingProvider implements LLMProvider, AutoCloseable {
        private final String name;
        final AtomicBoolean closed = new AtomicBoolean();

        CloseTrackingProvider(String name) {
            this.name = name;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
