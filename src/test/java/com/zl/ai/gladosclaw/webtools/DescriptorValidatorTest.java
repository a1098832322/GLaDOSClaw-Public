package com.zl.ai.gladosclaw.webtools;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DescriptorValidatorTest {

    private final DescriptorValidator validator = new DescriptorValidator();

    @Test
    void builtinDescriptorsAreValid() {
        assertTrue(validator.validate(BuiltinDescriptors.deepSeekSearch()).valid(),
                () -> errors(BuiltinDescriptors.deepSeekSearch()));
        assertTrue(validator.validate(BuiltinDescriptors.deepSeekFetch()).valid(),
                () -> errors(BuiltinDescriptors.deepSeekFetch()));
    }

    @Test
    void reportsFieldLevelErrors() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        d.setId("Bad ID");
        d.setDisplayName(" ");
        d.setCategory(null);
        d.getRequest().setMethod("TRACE");
        d.getRequest().setBaseUrl("https://user:pass@example.com");
        d.getRequest().setTimeoutMs(500);

        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("id"));
        assertTrue(paths(result).contains("displayName"));
        assertTrue(paths(result).contains("category"));
        assertTrue(paths(result).contains("request.method"));
        assertTrue(paths(result).contains("request.baseUrl"));
        assertTrue(paths(result).contains("request.timeoutMs"));
    }

    @Test
    void rejectsNonHttpBaseUrl() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        d.getRequest().setBaseUrl("ftp://example.com");
        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("request.baseUrl"));
    }

    @Test
    void validatesArgumentTypesRangesAndDuplicates() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        IntegrationDescriptor.ArgumentSpec duplicate =
                new IntegrationDescriptor.ArgumentSpec();
        duplicate.setName("query");
        duplicate.setType("date");
        duplicate.setMinimum(10.0);
        duplicate.setMaximum(1.0);
        d.getArguments().add(duplicate);

        d.getArguments().add(arg("badDefault", "integer", "not-a-number"));

        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("arguments[4].name"));
        assertTrue(paths(result).contains("arguments[4].type"));
        assertTrue(paths(result).contains("arguments[4].minimum"));
        assertTrue(paths(result).contains("arguments[5].defaultValue"));
    }

    @Test
    void validatesPlaceholders() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        ((LinkedHashMap<String, Object>) d.getRequest().getBody())
                .put("query", "{arg.unknown}");
        d.getRequest().getHeaders().put("X-Token", "{secret.unknown}");
        d.getRequest().setPath("/v1/tools/search/{taskId}");

        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("request.body.query"));
        assertTrue(paths(result).contains("request.headers[X-Token]"));
        assertTrue(paths(result).contains("request.path"));
    }

    @Test
    void validatesAuthSecretDeclaration() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        d.getAuth().setSecretKey("missingKey");
        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("auth.secretKey"));
    }

    @Test
    void validatesPollConfiguration() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        poll.setTaskIdPath("$.task_id");
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl("https://api.example.com");
        request.setPath("/tasks/{taskId}");
        request.getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        poll.setRequest(request);
        poll.setStatusPath("$.status");
        poll.setStatusMapping(new LinkedHashMap<>());
        poll.getStatusMapping().put("PENDING", "RUNNING");
        poll.getStatusMapping().put("OK", "SUCCESS");
        poll.setIntervalMs(10);
        poll.setMaxWaitMs(100);
        poll.setMaxAttempts(0);
        d.setPoll(poll);

        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("poll.statusMapping"));
        assertTrue(paths(result).contains("poll.intervalMs"));
        assertTrue(paths(result).contains("poll.maxWaitMs"));
        assertTrue(paths(result).contains("poll.maxAttempts"));
    }

    @Test
    void validPollPasses() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        poll.setTaskIdPath("$.task_id");
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl("https://api.example.com");
        request.setPath("/tasks/{taskId}");
        request.getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        poll.setRequest(request);
        poll.setStatusPath("$.status");
        poll.getStatusMapping().put("PENDING", "RUNNING");
        poll.getStatusMapping().put("OK", "SUCCESS");
        poll.getStatusMapping().put("FAILED", "FAILURE");
        d.setPoll(poll);

        DescriptorValidator.Result result = validator.validate(d);
        assertTrue(result.valid(), () -> errors(d));
    }

    @Test
    void pollRequestRejectsArgumentPlaceholders() {
        IntegrationDescriptor d = BuiltinDescriptors.deepSeekSearch();
        IntegrationDescriptor.PollSpec poll = new IntegrationDescriptor.PollSpec();
        poll.setTaskIdPath("$.task_id");
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl("https://api.example.com");
        request.setPath("/tasks/{taskId}/{arg.query}");
        request.getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        poll.setRequest(request);
        poll.setStatusPath("$.status");
        poll.getStatusMapping().put("OK", "SUCCESS");
        poll.getStatusMapping().put("FAILED", "FAILURE");
        d.setPoll(poll);

        DescriptorValidator.Result result = validator.validate(d);
        assertFalse(result.valid());
        assertTrue(paths(result).contains("poll.request.path"));
    }

    @Test
    void validatesSearchAndFetchResponseContracts() {
        IntegrationDescriptor search = BuiltinDescriptors.deepSeekSearch();
        search.getResponse().setResultsPath(null);
        search.getResponse().getFields().remove("url");
        DescriptorValidator.Result searchResult = validator.validate(search);
        assertTrue(paths(searchResult).contains("response.resultsPath"));
        assertTrue(paths(searchResult).contains("response.fields.url"));

        IntegrationDescriptor fetch = BuiltinDescriptors.deepSeekFetch();
        fetch.getResponse().getFields().clear();
        DescriptorValidator.Result fetchResult = validator.validate(fetch);
        assertTrue(paths(fetchResult).contains("response.fields"));
    }

    @Test
    void normalizeAppliesDefaults() {
        IntegrationDescriptor d = new IntegrationDescriptor();
        d.setId("x1");
        d.setDisplayName("X");
        d.setCategory(IntegrationCategory.SEARCH);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod(null);
        request.setTimeoutMs(0);
        d.setRequest(request);
        d.setRateLimit(null);
        d.setRetry(null);
        d.setCache(null);

        IntegrationDescriptor normalized = validator.normalize(d);
        assertEquals("GET", normalized.getRequest().getMethod());
        assertEquals(15000, normalized.getRequest().getTimeoutMs());
        assertEquals(4, normalized.getRateLimit().getQps());
        assertEquals(8, normalized.getRateLimit().getBurst());
        assertEquals(3, normalized.getRetry().getMaxAttempts());
        assertEquals(60, normalized.getCache().getTtlSeconds());
    }

    private static IntegrationDescriptor.ArgumentSpec arg(String name, String type, Object def) {
        IntegrationDescriptor.ArgumentSpec spec = new IntegrationDescriptor.ArgumentSpec();
        spec.setName(name);
        spec.setType(type);
        spec.setDefaultValue(def);
        return spec;
    }

    private static List<String> paths(DescriptorValidator.Result result) {
        List<String> paths = new ArrayList<>();
        for (DescriptorValidator.ValidationError error : result.errors()) {
            paths.add(error.path());
        }
        return paths;
    }

    private static String errors(IntegrationDescriptor d) {
        return new DescriptorValidator().validate(d).errors().toString();
    }
}
