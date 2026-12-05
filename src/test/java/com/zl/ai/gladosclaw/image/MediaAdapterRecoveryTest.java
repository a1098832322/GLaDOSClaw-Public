package com.zl.ai.gladosclaw.image;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.providers.media.*;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class MediaAdapterRecoveryTest {
    @TempDir Path workspace;
    static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    @Test void twoRestartsAndModelChangesNeverResubmitAndRecoveredImageReachesHistory() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var submitted = new AtomicInteger(); var available = new AtomicBoolean();
        server.createContext("/jobs", ex -> {
            String response;
            if (ex.getRequestMethod().equals("POST")) { submitted.incrementAndGet(); response = "{\"id\":\"job-7\"}"; }
            else if (!available.get()) { ex.sendResponseHeaders(503, -1); ex.close(); return; }
            else response = "{\"status\":\"completed\",\"images\":[\"data:image/png;base64," + PNG + "\"]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8); ex.sendResponseHeaders(200, bytes.length); ex.getResponseBody().write(bytes); ex.close();
        }); server.start();
        try {
            var pack = MediaAdapterCatalog.JSON.readValue("""
                {"id":"recovery-test","name":"Recovery","version":"1.0.0","kind":"http","operations":{"generate":{
                  "mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},
                  "submit":{"id":"submit","path":"/jobs","body":{"text":"${input.prompt}"}},
                  "poll":{"request":{"id":"query","method":"GET","path":"/jobs/${task.id}"},"intervalMs":200},"outputsPath":"$.images"}}}
                """, MediaAdapterPack.class);
            var models = new ModelsConfig(); var catalog = new MediaAdapterCatalog(models); catalog.save(pack);
            var definition = new ModelsConfig.ModelDefinition(); definition.setType("image"); definition.setProvider("local"); definition.setModel("wire-id"); definition.setCostPerImage(0.1);
            MediaAdapterModels.apply(definition, catalog.bind(pack.getId(), "generate", "image")); models.getDefinitions().put("registered-image", definition);
            var providers = new ProvidersConfig(); var provider = new ProvidersConfig.ProviderConfig("http://127.0.0.1:" + server.getAddress().getPort()); provider.setApiKey("do-not-persist"); providers.addProvider("local", provider);
            var generation = new ImageGenerationService(models, providers);
            var sessions = new SessionManager(workspace.toString());
            var direct = new DirectImageModeService(generation, new GeneratedImageStore(workspace.toString(), null), sessions);
            var registry = new ImageTaskRegistry(workspace.toString());
            var service = new ImageGenerationTaskService(direct, generation, registry, workspace.toString());
            var task = service.create(new DirectImageModeService.Request("web:test", "tester", "image", "原始提示词", null, false, "registered-image", null, null, List.of(), null, null));
            awaitTerminal(task); assertEquals(1, submitted.get()); assertTrue(task.toApiJson().path("recoverable").asBoolean());
            var restart1 = new ImageTaskRegistry(workspace.toString());
            var restart2 = new ImageTaskRegistry(workspace.toString());
            var restored = restart2.get(task.taskId()); assertNotNull(restored); assertTrue(restored.toApiJson().path("recoverable").asBoolean());
            assertEquals(1, restart2.activeBySession("web:test").size());
            models.getDefinitions().clear(); models.getAdapterPackages().clear(); available.set(true);
            var restartedSessions = new SessionManager(workspace.toString());
            var recovery = new ImageGenerationTaskService(new DirectImageModeService(generation, new GeneratedImageStore(workspace.toString(), null), restartedSessions), generation, restart2, workspace.toString());
            recovery.recover(task.taskId()); awaitTerminal(restored);
            assertEquals(ImageTaskPhase.SUCCEEDED, restored.phase(), restored.errorMessage());
            assertEquals(1, submitted.get(), "恢复只查询旧任务");
            assertEquals(1, restored.results().size()); assertTrue(Files.isRegularFile(workspace.resolve(restored.results().get(0).reference())));
            var history = new SessionManager(workspace.toString()).getHistory("web:test");
            assertEquals("assistant", history.get(history.size() - 1).getRole());
            assertEquals("succeeded", history.get(history.size() - 1).getImageStatus());
            String journal = Files.readString(workspace.resolve("image-tasks/task-journal.jsonl"));
            assertFalse(journal.contains("do-not-persist"));
        } finally { server.stop(0); }
    }
    private void awaitTerminal(ImageTaskRecord record) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (!record.isTerminal() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertTrue(record.isTerminal(), record.toApiJson().toString());
        // Terminal is set just before the last journal append; allow the worker to finish persistence.
        Thread.sleep(50);
    }

    @Test void videoRecoveryUsesPinnedBindingAndOpaqueIdAfterModelRemoval() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var submitted = new AtomicInteger(); var available = new AtomicBoolean();
        String video = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("src/test/resources/media/sample.mp4")));
        server.createContext("/jobs", ex -> {
            String response;
            if (ex.getRequestMethod().equals("POST")) { submitted.incrementAndGet(); response = "{\"id\":\"job/7: a?\"}"; }
            else if (!available.get()) { ex.sendResponseHeaders(503, -1); ex.close(); return; }
            else {
                assertEquals("/jobs/job%2F7%3A%20a%3F", ex.getRequestURI().getRawPath());
                response = "{\"status\":\"completed\",\"videos\":[\"data:video/mp4;base64," + video + "\"]}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8); ex.sendResponseHeaders(200, bytes.length); ex.getResponseBody().write(bytes); ex.close();
        }); server.start();
        try {
            var pack = MediaAdapterCatalog.JSON.readValue("""
                {"id":"video-recovery","name":"Video recovery","version":"1.0.0","kind":"http","operations":{"generate":{
                  "mediaType":"video","tasks":["t2v"],"parameters":{"prompt":{"required":true}},
                  "submit":{"id":"submit","path":"/jobs"},
                  "poll":{"request":{"id":"query","method":"GET","path":"/jobs/${task.id}"},"intervalMs":200},"outputsPath":"$.videos"}}}
                """, MediaAdapterPack.class);
            var models = new ModelsConfig(); var catalog = new MediaAdapterCatalog(models); catalog.save(pack);
            var definition = new ModelsConfig.ModelDefinition(); definition.setType("video"); definition.setProvider("local"); definition.setModel("wire-video");
            MediaAdapterModels.apply(definition, catalog.bind(pack.getId(), "generate", "video")); models.getDefinitions().put("registered-video", definition);
            var providers = new ProvidersConfig(); var provider = new ProvidersConfig.ProviderConfig("http://127.0.0.1:" + server.getAddress().getPort()); provider.setApiKey("video-secret"); providers.addProvider("local", provider);
            var generation = new VideoGenerationService(models, providers);
            var direct = new DirectVideoModeService(generation, new com.zl.ai.gladosclaw.tools.GeneratedVideoStore(workspace.toString(), null), new SessionManager(workspace.toString()));
            var registry = new VideoTaskRegistry(workspace.toString());
            var service = new VideoGenerationTaskService(direct, generation, registry);
            var request = new VideoGenerationRequest("视频提示词"); request.setModelName("registered-video");
            var task = service.create("web:video", "tester", request); awaitTerminal(task);
            assertEquals(1, submitted.get()); assertTrue(task.toApiJson().path("recoverable").asBoolean());
            registry = new VideoTaskRegistry(workspace.toString()); registry = new VideoTaskRegistry(workspace.toString());
            var restored = registry.get(task.taskId()); assertNotNull(restored);
            models.getDefinitions().clear(); models.getAdapterPackages().clear(); available.set(true);
            var recovery = new VideoGenerationTaskService(direct, generation, registry);
            assertTrue(recovery.recover(restored)); awaitTerminal(restored);
            assertEquals(ImageTaskPhase.SUCCEEDED, restored.phase(), restored.errorMessage());
            assertEquals("registered-video", restored.model()); assertEquals(1, submitted.get());
            assertTrue(Files.isRegularFile(workspace.resolve(restored.video().reference())));
            var history = new SessionManager(workspace.toString()).getHistory("web:video");
            assertEquals("succeeded", history.get(history.size() - 1).getVideoStatus());
            assertFalse(Files.readString(workspace.resolve("video-tasks/task-journal.jsonl")).contains("video-secret"));
        } finally { server.stop(0); }
    }

    private void awaitTerminal(VideoTaskRecord record) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (!record.isTerminal() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertTrue(record.isTerminal(), record.toApiJson().toString()); Thread.sleep(50);
    }
}
