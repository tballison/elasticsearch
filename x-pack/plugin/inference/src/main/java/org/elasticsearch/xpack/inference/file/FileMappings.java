/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.cluster.metadata.IndexMetadata;
import org.elasticsearch.common.settings.Setting;
import org.elasticsearch.index.mapper.InferenceMetadataFieldsMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Core mapping of an index that receives files, and the comparison of that mapping against an existing index's mapping
 * so missing fields can be added and incompatible ones reported. Port of the prototype's {@code CORE_PROPS}/{@code diff_props}.
 * PoC.
 */
public final class FileMappings {

    /**
     * Inference endpoint written into the {@code content} mapping of indices the file API creates. Documents carry their own vectors,
     * so the endpoint is needed only for query-time inference ({@code semantic}/{@code match} on {@code content}); it must produce
     * vectors compatible with the extraction service's.
     */
    public static final Setting<String> INFERENCE_ID_SETTING = Setting.simpleString(
        "xpack.inference.file.inference_id",
        "doc-ai-embeddings",
        Setting.Property.NodeScope
    );

    /** Semantic field holding the extracted text and its chunks. */
    public static final String CONTENT_FIELD = InferenceMetadataFieldsMapper.FILE_API_CONTENT_FIELD;

    /**
     * Plain {@code text} multi-field of {@link #CONTENT_FIELD}: the lexical index. A {@code match} on a {@code semantic_text} field is
     * a semantic query (and fails when the inference endpoint is missing), so lexical search goes to {@code content.text}.
     */
    public static final String CONTENT_TEXT_SUBFIELD = "text";

    /** Key under {@code _meta} holding the file API's per-index state ({@code _meta.doc_ai.attachments}). */
    public static final String META_KEY = InferenceMetadataFieldsMapper.FILE_API_META_KEY;

    /** Field types a text-ish core value can still be indexed into when the user mapped a core field differently. */
    /**
     * The semantic fields of an index whose chunks only ever come from the file API: Elasticsearch must never compute inference
     * for them, because that would replace the parser's chunks, vectors and locators with its own. Empty for any index the file
     * API did not set up.
     * <p>
     * PoC: read from the {@code _meta} marker, which means parsing the index mapping. The real form is a parameter on the field,
     * carried in the index's inference field metadata.
     * </p>
     */
    public static Set<String> suppliedOnlyFields(IndexMetadata indexMetadata) {
        if (indexMetadata.getInferenceFields().containsKey(CONTENT_FIELD) == false || indexMetadata.mapping() == null) {
            return Set.of();
        }
        return indexMetadata.mapping().sourceAsMap().get("_meta") instanceof Map<?, ?> meta && meta.get(META_KEY) instanceof Map<?, ?>
            ? Set.of(CONTENT_FIELD)
            : Set.of();
    }

    public static final Set<String> STRINGY = Set.of("text", "keyword", "match_only_text", "wildcard", "constant_keyword");

    private FileMappings() {}

    /** Conflicting core field: dotted {@code field} is mapped as {@code have}, the file API expects {@code want}. */
    public record Conflict(String field, String have, String want) {}

    /**
     * @param missing properties (in mapping {@code properties} form) to add to the existing mapping
     * @param conflicts fields present with a different type
     */
    public record MappingDiff(Map<String, Object> missing, List<Conflict> conflicts) {}

    /**
     * Fresh, mutable, deep copy of the default mapping {@code properties} for a file index. {@code model_settings} are left out of
     * {@code content}: the first document's {@code _inference_fields} (or the endpoint, if it exists) supplies them.
     *
     * @param inferenceId inference endpoint of {@code content}; used at search time only, since documents carry their vectors
     */
    public static Map<String, Object> coreProperties(String inferenceId) {
        Map<String, Object> p = new LinkedHashMap<>();
        Map<String, Object> content = type("semantic_text");
        content.put("inference_id", inferenceId);
        Map<String, Object> contentFields = new LinkedHashMap<>();
        contentFields.put(CONTENT_TEXT_SUBFIELD, type("text"));
        content.put("fields", contentFields);
        p.put(CONTENT_FIELD, content);
        p.put("title", textKeyword());
        p.put("author", textKeyword());
        p.put("created", date());
        p.put("modified", date());
        p.put("language", type("keyword"));
        p.put("content_type", type("keyword"));
        Map<String, Object> pageCount = type("integer");
        pageCount.put("ignore_malformed", true);
        p.put("page_count", pageCount);
        Map<String, Object> fileProps = new LinkedHashMap<>();
        fileProps.put("name", type("keyword"));
        fileProps.put("size", type("long"));
        fileProps.put("sha256", type("keyword"));
        fileProps.put("source_uri", type("keyword"));
        p.put("file", properties(fileProps));
        p.put("file_id", type("keyword"));
        p.put("container_id", type("keyword"));
        p.put("embedded_path", type("keyword"));
        p.put("embedded_id_path", type("keyword"));
        p.put("depth", type("integer"));
        p.put("resource_type", type("keyword"));
        p.put("parse_status", type("keyword"));
        Map<String, Object> warnings = type("keyword");
        warnings.put("ignore_above", 1024);
        p.put("warnings", warnings);
        Map<String, Object> metadata = type("flattened");
        metadata.put("ignore_above", 1024);
        p.put("metadata", metadata);
        return p;
    }

    /**
     * Compares wanted mapping properties against existing ones. A field absent from {@code have} is reported in
     * {@link MappingDiff#missing}; a field whose {@code type} (default {@code object}) differs is a {@link Conflict} and is
     * not descended into; matching object/nested fields are compared recursively and only their missing sub-fields are
     * reported, wrapped in their parent's {@code type} (omitted for {@code object}) and {@code properties}.
     */
    public static MappingDiff diff(Map<String, Object> want, Map<String, Object> have) {
        Map<String, Object> missing = new LinkedHashMap<>();
        List<Conflict> conflicts = new ArrayList<>();
        diff(want, have, "", missing, conflicts);
        return new MappingDiff(missing, conflicts);
    }

    private static void diff(
        Map<String, Object> want,
        Map<String, Object> have,
        String prefix,
        Map<String, Object> missing,
        List<Conflict> conflicts
    ) {
        for (Map.Entry<String, Object> entry : want.entrySet()) {
            String name = entry.getKey();
            Map<String, Object> spec = asMap(entry.getValue());
            String full = prefix + name;
            Map<String, Object> h = asMap(have.get(name));
            if (h == null) {
                missing.put(name, entry.getValue());
                continue;
            }
            Object wt = spec.getOrDefault("type", "object");
            Object ht = h.getOrDefault("type", "object");
            if (Objects.equals(wt, ht) == false) {
                conflicts.add(new Conflict(full, Objects.toString(ht, null), Objects.toString(wt, null)));
            } else if (spec.containsKey("properties")) {
                Map<String, Object> subMissing = new LinkedHashMap<>();
                Map<String, Object> hp = asMap(h.getOrDefault("properties", Map.of()));
                diff(asMap(spec.get("properties")), hp == null ? Map.of() : hp, full + ".", subMissing, conflicts);
                if (subMissing.isEmpty() == false) {
                    Map<String, Object> wrapped = new LinkedHashMap<>();
                    if ("object".equals(wt) == false) {
                        wrapped.put("type", wt);
                    }
                    wrapped.put("properties", subMissing);
                    missing.put(name, wrapped);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static Map<String, Object> type(String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        return m;
    }

    private static Map<String, Object> textKeyword() {
        Map<String, Object> kw = type("keyword");
        kw.put("ignore_above", 256);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("keyword", kw);
        Map<String, Object> m = type("text");
        m.put("fields", fields);
        return m;
    }

    private static Map<String, Object> date() {
        Map<String, Object> m = type("date");
        m.put("format", "strict_date_optional_time||epoch_millis");
        m.put("ignore_malformed", true);
        return m;
    }

    private static Map<String, Object> properties(Map<String, Object> props) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("properties", props);
        return m;
    }
}
