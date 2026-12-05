package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonPathTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonNode sample() throws Exception {
        return MAPPER.readTree("""
                {
                  "results": [
                    {"title": "A", "meta": {"score": 1.5}},
                    {"title": "B", "meta": {"score": 2}}
                  ],
                  "a b": {"c": [10, 20]},
                  "empty": [],
                  "scalar": "x",
                  "nested": {"items": [{"name": "n1"}, {"name": "n2"}]}
                }
                """);
    }

    @Test
    void readsFieldsIndexesAndQuotedNames() throws Exception {
        JsonNode root = sample();
        assertEquals("A", JsonPath.read(root, "$.results[0].title").asText());
        assertEquals(20, JsonPath.read(root, "$['a b'].c[1]").asInt());
        assertEquals("x", JsonPath.read(root, "scalar").asText());
        assertEquals(1.5, JsonPath.read(root, "$.results[0].meta.score").asDouble());
    }

    @Test
    void returnsNullForMissingPaths() throws Exception {
        JsonNode root = sample();
        assertNull(JsonPath.read(root, "$.missing"));
        assertNull(JsonPath.read(root, "$.results[99].title"));
        assertNull(JsonPath.read(root, "$.scalar.child"));
        assertNull(JsonPath.read(null, "$.scalar"));
    }

    @Test
    void readListExpandsArraysAndWildcards() throws Exception {
        JsonNode root = sample();
        List<JsonNode> results = JsonPath.readList(root, "$.results");
        assertEquals(2, results.size());
        assertEquals("A", results.get(0).get("title").asText());

        List<JsonNode> names = JsonPath.readList(root, "$.nested.items[*].name");
        assertEquals(List.of("n1", "n2"),
                names.stream().map(JsonNode::asText).toList());

        assertEquals(List.of(), JsonPath.readList(root, "$.missing[*]"));
    }

    @Test
    void detectsMissingOrEmptyArray() throws Exception {
        JsonNode root = sample();
        assertTrue(JsonPath.isMissingOrEmptyArray(root, "$.empty"));
        assertTrue(JsonPath.isMissingOrEmptyArray(root, "$.missing"));
        assertFalse(JsonPath.isMissingOrEmptyArray(root, "$.results"));
        assertFalse(JsonPath.isMissingOrEmptyArray(root, "$.scalar"));
    }
}
