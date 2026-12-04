/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.test.ESTestCase;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

public class FileMappingsTests extends ESTestCase {

    private static final String ID = "my-endpoint";

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sub(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }

    public void testCorePropertiesIsFreshMutableCopy() {
        Map<String, Object> a = FileMappings.coreProperties(ID);
        sub(sub(a, "content"), "fields").put("other", Map.of("type", "keyword"));
        a.remove("title");
        Map<String, Object> b = FileMappings.coreProperties(ID);
        assertThat(b, hasKey("title"));
        assertThat(sub(b, "page_count").get("ignore_malformed"), equalTo(true));
        assertThat(b, not(hasKey("chunks")));
    }

    public void testContentIsSemanticTextWithLexicalSubField() {
        Map<String, Object> content = sub(FileMappings.coreProperties(ID), "content");
        assertThat(content, equalTo(Map.of("type", "semantic_text", "inference_id", ID, "fields", Map.of("text", Map.of("type", "text")))));
        assertThat(content, not(hasKey("model_settings")));
    }

    public void testInferenceIdSettingDefault() {
        assertThat(FileMappings.INFERENCE_ID_SETTING.getKey(), equalTo("xpack.inference.file.inference_id"));
        assertThat(FileMappings.INFERENCE_ID_SETTING.get(Settings.EMPTY), equalTo("doc-ai-embeddings"));
    }

    public void testDiffAgainstEmptyMappingReportsEverythingMissing() {
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), Map.of());
        assertThat(d.missing(), equalTo(FileMappings.coreProperties(ID)));
        assertTrue(d.conflicts().isEmpty());
    }

    public void testDiffAgainstSelfIsEmpty() {
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), FileMappings.coreProperties(ID));
        assertTrue(d.missing().isEmpty());
        assertTrue(d.conflicts().isEmpty());
    }

    /** Mirrors the prototype's "pre-created index, title mapped as keyword" case. */
    public void testPreCreatedIndexWithConflictingTypes() {
        Map<String, Object> have = Map.of("title", Map.of("type", "keyword"), "created", Map.of("type", "long"));
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), have);
        assertThat(
            d.conflicts(),
            contains(new FileMappings.Conflict("title", "keyword", "text"), new FileMappings.Conflict("created", "long", "date"))
        );
        assertThat(d.missing(), not(hasKey("title")));
        assertThat(d.missing(), not(hasKey("created")));
        assertThat(d.missing(), hasKey("content"));
        assertThat(d.missing().size(), equalTo(FileMappings.coreProperties(ID).size() - 2));
        assertTrue(FileMappings.STRINGY.contains("keyword"));
        assertFalse(FileMappings.STRINGY.contains("long"));
    }

    public void testPartialObjectReportsOnlyMissingSubFieldsWithoutObjectType() {
        Map<String, Object> have = Map.of("file", Map.of("properties", Map.of("name", Map.of("type", "keyword"))));
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), have);
        Map<String, Object> file = sub(d.missing(), "file");
        assertThat(file, not(hasKey("type")));
        assertThat(sub(file, "properties").keySet(), contains("size", "sha256", "source_uri"));
        assertTrue(d.conflicts().isEmpty());
    }

    public void testPartialObjectReportsDottedConflicts() {
        Map<String, Object> have = Map.of("file", Map.of("properties", Map.of("size", Map.of("type", "keyword"))));
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), have);
        assertThat(sub(sub(d.missing(), "file"), "properties").keySet(), contains("name", "sha256", "source_uri"));
        assertThat(d.conflicts(), contains(new FileMappings.Conflict("file.size", "keyword", "long")));
    }

    public void testTypeMismatchIsNotDescended() {
        Map<String, Object> have = Map.of("file", Map.of("type", "keyword"), "content", Map.of("type", "text"));
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), have);
        assertThat(
            d.conflicts(),
            containsInAnyOrder(
                new FileMappings.Conflict("file", "keyword", "object"),
                new FileMappings.Conflict("content", "text", "semantic_text")
            )
        );
        assertThat(d.missing(), not(hasKey("file")));
        assertThat(d.missing(), not(hasKey("content")));
    }

    public void testWantedOrderIsPreserved() {
        FileMappings.MappingDiff d = FileMappings.diff(FileMappings.coreProperties(ID), Map.of("content", Map.of("type", "text")));
        List<String> keys = List.copyOf(d.missing().keySet());
        assertThat(keys.get(0), equalTo("title"));
        assertThat(keys.get(keys.size() - 1), equalTo("metadata"));
    }
}
