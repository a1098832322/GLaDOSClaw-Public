package com.zl.ai.gladosclaw.web.handler;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigMetadataCatalogTest {
    @Test
    void exposesUniqueExplainableFieldsAcrossAllSevenCategories() {
        var fields = ConfigMetadataCatalog.catalog();
        var ids = new HashSet<String>();
        assertTrue(fields.size() >= 35);
        assertEquals(7, ConfigMetadataCatalog.categories().size());
        for (Map<String, Object> field : fields) {
            assertTrue(ids.add(String.valueOf(field.get("id"))), "duplicate field id");
            for (String key : new String[]{"id", "key", "name", "category", "type", "meaning",
                    "effect", "scope", "defaultSource", "emptySemantics", "constraints", "source",
                    "editable", "activation", "risk"}) {
                assertFalse(String.valueOf(field.get(key)).isBlank(), "missing metadata: " + key);
            }
            assertTrue(ConfigMetadataCatalog.categories().contains(field.get("category")));
        }
    }
}
