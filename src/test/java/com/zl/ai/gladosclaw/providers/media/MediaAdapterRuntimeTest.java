package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.providers.imagetask.*;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class MediaAdapterRuntimeTest {
    static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    HttpServer server;
    ProvidersConfig.ProviderConfig provider;
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.start();
        provider = new ProvidersConfig.ProviderConfig("http://127.0.0.1:" + server.getAddress().getPort()); provider.setApiKey("test-secret");
    }
    @AfterEach void cleanup() { server.stop(0); }
    MediaAdapterPack pack(String operation) throws Exception {
        return MediaAdapterCatalog.JSON.readValue("""
                {"id":"custom-test","name":"Test API","version":"1.0.0","kind":"http","operations":{"generate":%s}}
                """.formatted(operation), MediaAdapterPack.class);
    }
    ModelsConfig.ModelDefinition model(MediaAdapterPack pack) {
        var binding = new MediaAdapterBinding(); binding.setId(pack.getId()); binding.setSnapshot(pack); binding.setOperation("generate");
        var model = new ModelsConfig.ModelDefinition(); model.setType("image"); model.setProvider("custom"); model.setModel("arbitrary-alias");
        MediaAdapterModels.apply(model, binding); return model;
    }
    void respond(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
    }
    @Test void executesSyncAndPreservesTypedParameters() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true},"strength":{"type":"number","min":0,"max":1}},
                 "submit":{"id":"submit","path":"/generate","body":{"model":"${model}","text":"${input.prompt}","strength":"${input.strength}","optional":"${input.unset}"}},"outputsPath":"$.images"}
                """);
        List<JsonNode> sent = new ArrayList<>();
        server.createContext("/generate", ex -> { assertEquals("Bearer test-secret", ex.getRequestHeaders().getFirst("Authorization")); assertNotNull(ex.getRequestHeaders().getFirst("Idempotency-Key")); sent.add(MediaAdapterCatalog.JSON.readTree(ex.getRequestBody())); respond(ex, "{\"images\":[\"data:image/png;base64," + PNG + "\"]}"); });
        var request = new ImageGenerationRequest("cat \"quoted\""); request.setOptions(Map.of("strength", 0.6));
        var result = new MediaAdapterRuntime().image(request, model(pack), provider, new CancellationToken(), null);
        assertEquals(1, result.getImages().size()); assertEquals("image/png", result.getImages().get(0).getMimeType());
        assertEquals("arbitrary-alias", sent.get(0).path("model").asText()); assertTrue(sent.get(0).path("strength").isNumber());
        assertEquals(request.getPrompt(), sent.get(0).path("text").asText()); assertFalse(sent.get(0).has("optional"));
    }
    @Test void supportsUploadPollAndSeparateResultWithoutResubmission() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["i2i"],"parameters":{"prompt":{"required":true}},"inputs":{"referenceImages":{"min":1,"max":1}},
                 "prepare":[{"id":"upload","path":"/upload","files":{"image":"${input.referenceImages[0]}"}}],
                 "submit":{"id":"submit","path":"/jobs","body":{"asset":"${steps.upload.id}","text":"${input.prompt}"}},
                 "poll":{"request":{"id":"poll","method":"GET","path":"/jobs/${task.id}"},"intervalMs":200},
                 "result":{"id":"result","method":"GET","path":"/result/${task.id}"},"outputsPath":"$.images"}
                """);
        AtomicInteger submits = new AtomicInteger(), polls = new AtomicInteger();
        server.createContext("/upload", ex -> { assertTrue(ex.getRequestHeaders().getFirst("Content-Type").startsWith("multipart/form-data")); assertTrue(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1).contains("name=\"image\"")); respond(ex, "{\"id\":\"asset-7\"}"); });
        server.createContext("/jobs", ex -> {
            if (ex.getRequestMethod().equals("POST")) { submits.incrementAndGet(); assertEquals("asset-7", MediaAdapterCatalog.JSON.readTree(ex.getRequestBody()).path("asset").asText()); respond(ex, "{\"id\":\"job-9\"}"); }
            else respond(ex, "{\"status\":\"" + (polls.incrementAndGet() == 1 ? "running" : "completed") + "\"}");
        });
        server.createContext("/result/job-9", ex -> respond(ex, "{\"images\":[\"data:image/png;base64," + PNG + "\"]}"));
        var request = new ImageGenerationRequest("edit"); request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", PNG)));
        var result = new MediaAdapterRuntime().image(request, model(pack), provider, null, null);
        assertEquals(1, result.getImages().size()); assertEquals(1, submits.get()); assertEquals(2, polls.get());
    }
    @Test void workflowBindsExactNodeAndChecksDependencies() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},
                 "workflow":{"7":{"class_type":"TextNode","inputs":{"text":"old"}}},"bindings":{"/7/inputs/text":"${input.prompt}"},"requiredNodes":["TextNode"],
                 "submit":{"id":"submit","path":"/prompt","body":{"prompt":"${workflow}"}},"outputsPath":"$.output"}
                """); pack.setKind("workflow");
        server.createContext("/object_info", ex -> respond(ex, "{\"TextNode\":{}}"));
        server.createContext("/prompt", ex -> { assertEquals("new", MediaAdapterCatalog.JSON.readTree(ex.getRequestBody()).at("/prompt/7/inputs/text").asText()); respond(ex, "{\"output\":\"data:image/png;base64," + PNG + "\"}"); });
        assertEquals(1, new MediaAdapterRuntime().image(new ImageGenerationRequest("new"), model(pack), provider, null, null).getImages().size());
    }
    @Test void cancellationQueriesAndCancelsTheOriginalTaskOnce() throws Exception {
        var pack = pack("""
            {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},
             "submit":{"id":"submit","path":"/jobs"},
             "poll":{"request":{"id":"poll","method":"GET","path":"/jobs/${task.id}"},"intervalMs":200},
             "cancel":{"id":"cancel","path":"/cancel/${task.id}"},"outputsPath":"$.images"}
            """);
        var submits = new AtomicInteger(); var polls = new AtomicInteger(); var cancels = new AtomicInteger();
        var token = new CancellationToken();
        server.createContext("/jobs", ex -> {
            if (ex.getRequestMethod().equals("POST")) {
                submits.incrementAndGet(); respond(ex, "{\"id\":\"original\"}");
            } else {
                polls.incrementAndGet(); respond(ex, "{\"status\":\"running\"}"); token.cancel();
            }
        });
        server.createContext("/cancel/original", ex -> { cancels.incrementAndGet(); respond(ex, "{}"); });
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> new MediaAdapterRuntime().image(new ImageGenerationRequest("test"), model(pack), provider, token, null));
        assertEquals(1, submits.get()); assertEquals(1, polls.get()); assertEquals(1, cancels.get());
    }

    @Test void legacyModelsRejectUndeclaredExtensionOptions() {
        var definition = new ModelsConfig.ModelDefinition();
        var image = new ImageGenerationRequest("test"); image.setOptions(Map.of("strength", 0.5));
        var video = new VideoGenerationRequest("test"); video.setOptions(Map.of("strength", 0.5));
        assertThrows(IllegalArgumentException.class, () -> BuiltinMediaOptions.image(image, definition));
        assertThrows(IllegalArgumentException.class, () -> BuiltinMediaOptions.video(video, definition));
    }
    @Test void ambiguousSubmitAndUnknownPollStateAreNotRetried() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},"submit":{"id":"submit","path":"/broken"},"outputsPath":"$.images"}
                """);
        server.createContext("/broken", ex -> { ex.sendResponseHeaders(500, -1); ex.close(); });
        ImageTaskException failure = assertThrows(ImageTaskException.class, () -> new MediaAdapterRuntime().image(new ImageGenerationRequest("test"), model(pack), provider, null, null));
        assertTrue(failure.afterSubmission()); assertEquals(ImageTaskState.SUBMISSION_UNKNOWN, failure.state());
        var catalog = new ModelsConfig(); catalog.getDefinitions().put("first", model(pack));
        var providers = new ProvidersConfig(); providers.addProvider("custom", provider);
        assertThrows(IllegalStateException.class, () -> new ImageGenerationService(catalog, providers).generate(new ImageGenerationRequest("test")));
    }
    @Test void inputsAreValidatedBeforeNetworkAndPreviewIsOffline() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true},"strength":{"type":"integer","min":1,"max":3}},"submit":{"id":"submit","path":"/never"}}
                """);
        var request = new ImageGenerationRequest("test"); request.setOptions(Map.of("strength", 8));
        assertThrows(IllegalArgumentException.class, () -> new MediaAdapterRuntime().image(request, model(pack), provider, null, null));
        request.setOptions(Map.of("strength", 2));
        var preview = new MediaAdapterRuntime().preview(MediaAdapterInputs.image(request), model(pack), provider);
        assertFalse(preview.path("networkSent").asBoolean()); assertFalse(preview.toString().contains("test-secret"));
    }
    @Test void codeAdapterUsesSameInputsOutputsAndOwnerLifecycle() throws Exception {
        var pack = pack("""
                {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},"outputsPath":"$.images"}
                """); pack.setKind("plugin"); pack.setPluginId("local-plugin");
        var plugins = new MediaAdapterPlugins();
        plugins.register("local-plugin", new MediaAdapterPlugin() {
            public MediaAdapterPack describe() { return pack; }
            public JsonNode submit(String op, JsonNode context, Connection connection, CancellationToken token) throws Exception {
                assertEquals("test", context.at("/input/prompt").asText()); assertEquals("test-secret", connection.apiKey());
                return MediaAdapterCatalog.JSON.readTree("{\"images\":[\"data:image/png;base64," + PNG + "\"]}");
            }
        });
        var runtime = new MediaAdapterRuntime(new TaskHttpClient(), plugins);
        assertEquals(1, runtime.image(new ImageGenerationRequest("test"), model(pack), provider, null, null).getImages().size());
        plugins.unregisterOwner("local-plugin");
        assertThrows(IllegalArgumentException.class, () -> runtime.image(new ImageGenerationRequest("test"), model(pack), provider, null, null));
    }
    @Test void aliasesUseExplicitVideoProfileInsteadOfNameGuessing() {
        var models = new ModelsConfig(); var catalog = new MediaAdapterCatalog(models);
        var binding = catalog.bind("builtin-video-wan3", "generate", "video");
        var model = new ModelsConfig.ModelDefinition(); model.setType("video"); model.setModel("my-reseller-alias"); MediaAdapterModels.apply(model, binding);
        assertDoesNotThrow(() -> VideoRequestBuilder.buildSubmitBody(new VideoGenerationRequest("test"), model));
        assertEquals("reference", VideoInputSupport.mode(model));
        var copy = MediaAdapterCatalog.copy(models, ModelsConfig.class); assertNotNull(copy.getAdapterPackages());
    }

    @Test void workflowHistorySupportsTaskKeysMissingPendingAndStructuredArtifactUrls() throws Exception {
        var pack = pack("""
            {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},
             "workflow":{"1":{"class_type":"TextNode","inputs":{"text":"old"}}},"bindings":{"/1/inputs/text":"${input.prompt}"},"requiredNodes":["TextNode"],
             "submit":{"id":"submit","path":"/prompt","body":{"prompt":"${workflow}"}},"taskIdPath":"$.prompt_id",
             "poll":{"request":{"id":"poll","method":"GET","path":"/history/${task.id}"},"statusPath":"$.${task.id}.status.status_str","missingStatus":"pending","intervalMs":200},
             "outputsPath":"$.${task.id}.outputs.*.images[*]","outputEncoding":"url","outputUrlTemplate":"/view?filename=${output.filename}&subfolder=${output.subfolder}&type=${output.type}"}
            """); pack.setKind("workflow");
        var polls = new AtomicInteger();
        server.createContext("/object_info", ex -> { assertEquals("Bearer test-secret", ex.getRequestHeaders().getFirst("Authorization")); respond(ex, "{\"TextNode\":{}}"); });
        server.createContext("/prompt", ex -> respond(ex, "{\"prompt_id\":\"job-99\"}"));
        server.createContext("/history/job-99", ex -> respond(ex, polls.incrementAndGet() == 1 ? "{}" : """
            {"job-99":{"status":{"status_str":"success"},"outputs":{"8":{"images":[{"filename":"a b.png","subfolder":"","type":"output"}]}}}}
            """));
        server.createContext("/view", ex -> {
            assertEquals("filename=a%20b.png&subfolder=&type=output", ex.getRequestURI().getRawQuery());
            assertNull(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = Base64.getDecoder().decode(PNG); ex.sendResponseHeaders(200, bytes.length); ex.getResponseBody().write(bytes); ex.close();
        });
        assertEquals(1, new MediaAdapterRuntime().image(new ImageGenerationRequest("test"), model(pack), provider, null, null).getImages().size());
        assertEquals(2, polls.get());
    }

    @Test void videoUsesGenericAdapterAndPricesTheDeclaredDuration() throws Exception {
        var pack = pack("""
            {"mediaType":"video","tasks":["t2v"],"parameters":{"prompt":{"required":true},"duration":{"type":"integer","min":1,"max":20,"defaultValue":8}},
             "submit":{"id":"submit","path":"/video","body":{"seconds":"${input.duration}"}},"outputsPath":"$.videos[*].data","outputMimeType":"video/mp4"}
            """);
        var definition = model(pack); definition.setType("video"); definition.setCostPerSecond(0.2);
        String video = Base64.getEncoder().encodeToString(new byte[] {0,0,0,24,'f','t','y','p','i','s','o','m'});
        server.createContext("/video", ex -> {
            assertEquals(9, MediaAdapterCatalog.JSON.readTree(ex.getRequestBody()).path("seconds").asInt());
            respond(ex, "{\"videos\":[{\"data\":\"" + video + "\"}]}");
        });
        var models = new ModelsConfig(); models.getDefinitions().put("video", definition);
        var providers = new ProvidersConfig(); providers.addProvider("custom", provider);
        var request = new VideoGenerationRequest("test"); request.setModelName("video"); request.setOptions(Map.of("duration", 9));
        var service = new VideoGenerationService(models, providers);
        assertEquals(1.8, service.estimateCost(request));
        var result = service.generate(request); assertEquals(1, result.getVideos().size()); assertEquals(1.8, result.getEstimatedCost());
    }

    @Test void builtinParametersReachTheExistingProtocolBuilders() throws Exception {
        var catalog = new MediaAdapterCatalog(new ModelsConfig());
        var definition = new ModelsConfig.ModelDefinition(); definition.setType("video"); definition.setModel("alias");
        MediaAdapterModels.apply(definition, catalog.bind("builtin-video-wan3", "generate", "video"));
        var request = new VideoGenerationRequest("test"); request.setOptions(Map.of("duration", 9, "audio", true));
        var body = VideoRequestBuilder.buildSubmitBody(BuiltinMediaOptions.video(request, definition), definition);
        assertEquals(9, body.path("parameters").path("duration").asInt()); assertTrue(body.path("parameters").path("audio").asBoolean());
        definition.setType("image"); MediaAdapterModels.apply(definition, catalog.bind("builtin-openai_images", "generate", "image"));
        var image = new ImageGenerationRequest("test"); image.setOptions(Map.of("count", 3));
        assertEquals(3, BuiltinMediaOptions.image(image, definition).getCount());
        assertFalse(catalog.get("builtin-google_generate_content").getOperations().get("generate").getParameters().containsKey("negativePrompt"));
    }

    @Test void rejectsUnresumablePollTemplatesAndDoesNotRetryRejectedOrInvalidSubmissions() throws Exception {
        var pack = pack("""
            {"mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},"submit":{"id":"submit","path":"/reject"},
             "poll":{"request":{"id":"poll","method":"GET","path":"/query/${input.prompt}"}},"outputsPath":"$.images"}
            """);
        assertThrows(IllegalArgumentException.class, () -> MediaAdapterCatalog.validate(pack, false));
        pack.getOperations().get("generate").setPoll(null);
        server.createContext("/reject", ex -> { ex.sendResponseHeaders(401, -1); ex.close(); });
        var failure = assertThrows(ImageTaskException.class, () -> new MediaAdapterRuntime().image(new ImageGenerationRequest("test"), model(pack), provider, null, null));
        assertEquals(ImageTaskState.SUBMIT_FAILED, failure.state()); assertFalse(failure.afterSubmission());
    }
    @Test void shippedAuthoringExamplesAreImportable() throws Exception {
        for (String example : List.of("http-image.json", "http-video-async.json", "comfy-workflow.json")) {
            var pack = MediaAdapterCatalog.JSON.readValue(java.nio.file.Path.of("docs/media-adapters/examples", example).toFile(), MediaAdapterPack.class);
            assertDoesNotThrow(() -> MediaAdapterCatalog.validate(pack, false), example);
        }
    }

}
