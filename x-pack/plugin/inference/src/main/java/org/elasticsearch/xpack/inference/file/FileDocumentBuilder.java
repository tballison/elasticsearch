/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.core.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Turns an extraction service response into the Elasticsearch documents of one file: a container document plus, depending on
 * the {@link AttachmentStrategy}, one document per attachment ({@code separate}), attachments merged into the container
 * ({@code flatten}), or nothing more ({@code skip}). Pure, no I/O. PoC.
 * <p>
 * The parser's chunks become the {@code semantic_text} chunks of {@code content}, written as {@code _inference_fields} so that
 * Elasticsearch stores the supplied vectors instead of running inference. A chunk is kept only if its offsets are a valid
 * {@code [start, end)} range of UTF-16 code units into this document's {@code content} and it has a usable vector; everything
 * else is skipped and reported in {@link BuiltDocument#warnings()}. Locators are mapped key by key into Elasticsearch's chunk
 * locator schema; anything outside it is dropped and reported. Non-locator chunk fields ({@code modality}, {@code producer},
 * {@code correlator}, {@code ocr}) are not carried: the semantic field's chunk has no place for them.
 */
public final class FileDocumentBuilder {

    /** Fields copied from an extracted document when present; {@code page_count} is coerced to an int. */
    static final List<String> CORE_DOC_FIELDS = List.of("title", "author", "created", "modified", "language", "content_type", "page_count");

    static final int MAX_WARNING_CHARS = 1000;

    static final String INFERENCE_FIELDS = "_inference_fields";

    private FileDocumentBuilder() {}

    /**
     * One Elasticsearch document derived from a file.
     *
     * @param id Elasticsearch {@code _id}: the file id for the container, file id + {@code id_path} for an attachment
     * @param type is "container" or "attachment"
     * @param path is "" for the container, else the attachment's {@code embedded_path} (may be null)
     * @param warnings problems found while building this document (skipped chunks, dropped locators); not part of the source
     */
    public record BuiltDocument(String id, Map<String, Object> source, String type, String path, List<String> warnings) {}

    /**
     * Builds the documents for {@code fileId}. Returns an empty list if the extraction has no container document.
     *
     * @param fields caller fields copied onto every document; core values win on collision
     * @param omitFields top-level core fields to drop (mapped incompatibly in the target index)
     * @param inferenceId the {@code inference_id} of the index's {@code semantic_text} {@code content} field; null when
     *                    {@code content} is not a semantic field, in which case no {@code _inference_fields} are written
     */
    public static List<BuiltDocument> build(
        String fileId,
        ExtractionResult ext,
        FileSource source,
        AttachmentStrategy strategy,
        Map<String, Object> fields,
        Set<String> omitFields,
        @Nullable String inferenceId
    ) {
        List<Map<String, Object>> docs = new ArrayList<>(ext.documents());
        docs.sort(Comparator.comparing((Map<String, Object> d) -> pathKey(idPath(d)), FileDocumentBuilder::comparePathKeys));
        Map<String, Object> container = null;
        List<Map<String, Object>> attachments = new ArrayList<>();
        for (Map<String, Object> d : docs) {
            if (idPath(d).isEmpty()) {
                if (container == null) {
                    container = d;
                }
            } else {
                attachments.add(d);
            }
        }
        if (container == null) {
            return List.of();
        }

        Map<String, Object> fileInfo = new LinkedHashMap<>();
        Object name = truthy(source.filename()) ? source.filename() : container.get("name");
        fileInfo.put("name", name);
        fileInfo.put("size", ext.size());
        fileInfo.put("sha256", ext.sha256());
        if (source.uri() != null) {
            fileInfo.put("source_uri", source.uri());
            if (truthy(name) == false) {
                fileInfo.put("name", source.uri().substring(source.uri().lastIndexOf('/') + 1));
            }
        }

        Map<String, List<String>> warnByPath = new HashMap<>();
        for (Map<String, Object> w : ext.warnings()) {
            Object idPath = w.containsKey("id_path") ? w.get("id_path") : "";
            String msg = truncateCodePoints(pyStr(w.get("key")) + ": " + pyStr(w.get("value")), MAX_WARNING_CHARS);
            warnByPath.computeIfAbsent(idPath == null ? null : idPath.toString(), k -> new ArrayList<>()).add(msg);
        }

        String status = ext.status() == null ? "ok" : ext.status();
        Map<String, Object> callerFields = fields == null ? Map.of() : fields;
        Set<String> omit = omitFields == null ? Set.of() : omitFields;
        Vectors vectors = new Vectors(ext.embeddingModel(), resolveDimensions(ext));
        boolean semantic = inferenceId != null && omit.contains(FileMappings.CONTENT_FIELD) == false;

        Map<String, Object> containerDoc = base(container, fileId, fileInfo, status, callerFields, warnByPath);
        ChunkStats containerStats = new ChunkStats();
        List<Map<String, Object>> containerChunks = semanticChunks(
            asList(container.get("chunks")),
            stringOrEmpty(containerDoc.get("content")),
            vectors,
            0,
            null,
            containerStats
        );
        List<BuiltDocument> out = new ArrayList<>();
        switch (strategy) {
            case SEPARATE -> {
                for (Map<String, Object> a : attachments) {
                    String esId = fileId + idPath(a);
                    Map<String, Object> doc = base(a, fileId, fileInfo, status, callerFields, warnByPath);
                    ChunkStats stats = new ChunkStats();
                    List<Map<String, Object>> chunks = semanticChunks(
                        asList(a.get("chunks")),
                        stringOrEmpty(doc.get("content")),
                        vectors,
                        0,
                        null,
                        stats
                    );
                    if (semantic) {
                        putInferenceFields(doc, inferenceId, vectors, chunks);
                    }
                    omit(doc, omit);
                    out.add(new BuiltDocument(esId, doc, "attachment", (String) a.get("embedded_path"), stats.warnings()));
                }
            }
            case FLATTEN -> flatten(containerDoc, containerChunks, attachments, vectors, warnByPath, containerStats);
            case SKIP -> {
            }
        }
        if (semantic) {
            putInferenceFields(containerDoc, inferenceId, vectors, containerChunks);
        }
        // applied after flatten so an omitted content/warnings field is not re-created by the merge
        omit(containerDoc, omit);
        out.add(0, new BuiltDocument(fileId, containerDoc, "container", "", containerStats.warnings()));
        return out;
    }

    private static void flatten(
        Map<String, Object> doc,
        List<Map<String, Object>> chunks,
        List<Map<String, Object>> attachments,
        Vectors vectors,
        Map<String, List<String>> warnByPath,
        ChunkStats stats
    ) {
        StringBuilder content = new StringBuilder(stringOrEmpty(doc.get("content")));
        for (Map<String, Object> a : attachments) {
            String aContent = stringOrEmpty(a.get("content"));
            if (isPyBlank(aContent) && truthy(a.get("chunks")) == false) {
                continue;
            }
            String id = idPath(a);
            Object label = truthy(a.get("embedded_path")) ? a.get("embedded_path") : truthy(a.get("name")) ? a.get("name") : id;
            content.append("\n\n---\n\n## Attachment: ").append(pyStr(label)).append("\n\n");
            Map<String, Object> embedded = new LinkedHashMap<>();
            embedded.put("id_path", id);
            Object attachmentName = truthy(a.get("name")) ? a.get("name") : a.get("embedded_path");
            if (attachmentName instanceof String n && n.isEmpty() == false) {
                embedded.put("name", n);
            }
            // offsets are UTF-16 code units, the unit of String#length
            chunks.addAll(semanticChunks(asList(a.get("chunks")), aContent, vectors, content.length(), embedded, stats));
            content.append(aContent);
            List<String> aWarnings = warnByPath.get(id);
            if (aWarnings != null) {
                List<String> docWarnings = asList(doc.computeIfAbsent("warnings", k -> new ArrayList<String>()));
                for (String w : aWarnings) {
                    docWarnings.add(id + " " + w);
                }
            }
        }
        doc.put("content", content.toString());
    }

    private static Map<String, Object> base(
        Map<String, Object> d,
        String fileId,
        Map<String, Object> fileInfo,
        String status,
        Map<String, Object> fields,
        Map<String, List<String>> warnByPath
    ) {
        Map<String, Object> doc = new LinkedHashMap<>(fields);
        for (String f : CORE_DOC_FIELDS) {
            if (d.containsKey(f) == false) {
                continue;
            }
            Object v = d.get(f);
            if (f.equals("page_count")) {
                Integer pc = toPyInt(v instanceof List<?> l ? (l.isEmpty() ? null : l.get(0)) : v);
                if (pc == null) {
                    continue;
                }
                v = pc;
            }
            doc.put(f, v);
        }
        doc.put("content", d.get("content") instanceof String c ? c : "");
        Map<String, Object> file = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : fileInfo.entrySet()) {
            if (e.getValue() != null) {
                file.put(e.getKey(), e.getValue());
            }
        }
        doc.put("file", file);
        doc.put("file_id", fileId);
        doc.put("depth", d.containsKey("depth") ? d.get("depth") : 0);
        doc.put("resource_type", d.get("resource_type"));
        doc.put("parse_status", status);
        doc.put("metadata", d.containsKey("metadata") ? d.get("metadata") : new LinkedHashMap<>());
        String idPath = idPath(d);
        if (idPath.isEmpty() == false) {
            doc.put("container_id", fileId);
            doc.put("embedded_path", d.get("embedded_path"));
            doc.put("embedded_id_path", idPath);
        }
        List<String> warnings = warnByPath.get(idPath);
        if (warnings != null && warnings.isEmpty() == false) {
            doc.put("warnings", new ArrayList<>(warnings));
        }
        return doc;
    }

    /**
     * Writes {@code _inference_fields.content}. Written even with no chunks: without it, Elasticsearch would run inference on
     * {@code content} itself (or fail the document when the endpoint does not exist). {@code model_settings} are omitted when the
     * extraction produced no vectors; the mapping then supplies them, if it has them.
     */
    private static void putInferenceFields(Map<String, Object> doc, String inferenceId, Vectors vectors, List<Map<String, Object>> chunks) {
        Map<String, Object> inference = new LinkedHashMap<>();
        inference.put("inference_id", inferenceId);
        if (vectors.dims() != null) {
            Map<String, Object> modelSettings = new LinkedHashMap<>();
            modelSettings.put("task_type", "text_embedding");
            modelSettings.put("dimensions", vectors.dims());
            modelSettings.put("similarity", "cosine");
            modelSettings.put("element_type", "float");
            inference.put("model_settings", modelSettings);
        }
        Map<String, Object> bySource = new LinkedHashMap<>();
        bySource.put(FileMappings.CONTENT_FIELD, chunks);
        inference.put("chunks", bySource);
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("inference", inference);
        Map<String, Object> inferenceFields = new LinkedHashMap<>();
        inferenceFields.put(FileMappings.CONTENT_FIELD, field);
        doc.put(INFERENCE_FIELDS, inferenceFields);
    }

    private static void omit(Map<String, Object> doc, Set<String> omit) {
        // top-level only; a conflicting sub-field (e.g. file.size) still fails the doc
        for (String f : omit) {
            doc.remove(f);
        }
    }

    /** Embedding model whose vectors are used, and their length ({@code null} when there are none). */
    record Vectors(@Nullable String model, @Nullable Integer dims) {}

    /** {@code embedding_dimensions} of the response, else the length of the first vector of the model. */
    @Nullable
    static Integer resolveDimensions(ExtractionResult ext) {
        if (ext.embeddingDimensions() != null && ext.embeddingDimensions() > 0) {
            return ext.embeddingDimensions();
        }
        for (Map<String, Object> d : ext.documents()) {
            for (Map<String, Object> c : FileDocumentBuilder.<Map<String, Object>>asList(d.get("chunks"))) {
                Object raw = rawVector(c, ext.embeddingModel());
                if (raw instanceof List<?> v && v.isEmpty() == false) {
                    return v.size();
                }
                if (raw instanceof String base64 && decodeBase64Vector(base64) instanceof float[] floats) {
                    return floats.length;
                }
            }
        }
        return null;
    }

    /** Why chunks were left out of a document's semantic chunks, and which locator data was dropped. */
    static final class ChunkStats {
        int ownText;
        int noVector;
        int badOffsets;
        final Map<String, Integer> droppedLocators = new TreeMap<>();

        void dropLocator(String what) {
            droppedLocators.merge(what, 1, Integer::sum);
        }

        List<String> warnings() {
            List<String> w = new ArrayList<>();
            if (ownText + noVector + badOffsets > 0) {
                w.add(
                    "chunks not stored as semantic chunks: "
                        + ownText
                        + " with their own text (inline resource, text not in content), "
                        + noVector
                        + " without a usable vector, "
                        + badOffsets
                        + " with offsets outside content"
                );
            }
            if (droppedLocators.isEmpty() == false) {
                w.add("chunk locator data outside the schema dropped: " + droppedLocators);
            }
            return w;
        }
    }

    /**
     * Converts extraction chunks of one extracted document to semantic-field chunks. Offsets are validated against
     * {@code content} (that document's text) and then shifted by {@code shift}. {@code embedded}, if given, is added as the
     * chunk's embedded locator when the chunk has none.
     */
    static List<Map<String, Object>> semanticChunks(
        List<Map<String, Object>> chunks,
        String content,
        Vectors vectors,
        int shift,
        @Nullable Map<String, Object> embedded,
        ChunkStats stats
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : chunks) {
            if (c.containsKey("text")) {
                stats.ownText++;
                continue;
            }
            Object rawLocators = c.get("locators");
            Object start = c.get("start_offset");
            Object end = c.get("end_offset");
            if (start == null && end == null && rawLocators instanceof Map<?, ?> l) {
                // pre-2026-12-03 contract: offsets in locators.text[0]
                Map<String, Object> t = first(l.get("text"));
                start = t.get("start_offset");
                end = t.get("end_offset");
            }
            Long s = integral(start);
            Long e = integral(end);
            if (s == null || e == null || s < 0 || s >= e || e > content.length()) {
                stats.badOffsets++;
                continue;
            }
            List<Double> vector = vector(c, vectors);
            if (vector == null) {
                stats.noVector++;
                continue;
            }
            Map<String, Object> locators = mapLocators(rawLocators, stats);
            if (embedded != null && locators.containsKey("embedded") == false) {
                locators.put("embedded", List.of(new LinkedHashMap<>(embedded)));
            }
            Map<String, Object> chunk = new LinkedHashMap<>();
            chunk.put("start_offset", s.intValue() + shift);
            chunk.put("end_offset", e.intValue() + shift);
            if (locators.isEmpty() == false) {
                chunk.put("locators", locators);
            }
            chunk.put("embeddings", vector);
            out.add(chunk);
        }
        return out;
    }

    @Nullable
    private static Object rawVector(Map<String, Object> chunk, @Nullable String model) {
        if (chunk.get("embeddings") instanceof Map<?, ?> embeddings) {
            if (truthy(model)) {
                return embeddings.get(model);
            }
            if (embeddings.size() == 1) {
                return embeddings.values().iterator().next();
            }
        }
        return null;
    }

    /** The chunk's vector if it has the expected length, finite components and a non-zero magnitude (cosine), else null. */
    @Nullable
    private static List<Double> vector(Map<String, Object> chunk, Vectors vectors) {
        if (vectors.dims() == null) {
            return null;
        }
        List<Double> v = numbers(rawVector(chunk, vectors.model()), vectors.dims());
        if (v == null) {
            return null;
        }
        double magnitude = 0;
        for (double d : v) {
            magnitude += d * d;
        }
        return magnitude > 0 ? v : null;
    }

    /**
     * Maps contract locators into Elasticsearch's chunk locator schema, type by type and key by key:
     * {@code paginated[{page, bbox?}]}, {@code spatial[{bbox?, label?}]}, {@code temporal[{start_ms, end_ms}]},
     * {@code embedded[{id_path, name?}]}. {@code text} is ignored (the chunk's offsets are its text position); other types,
     * other keys and malformed values are dropped and counted. Nothing is copied through unchecked.
     */
    static Map<String, Object> mapLocators(@Nullable Object raw, ChunkStats stats) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof Map<?, ?> == false) {
            stats.dropLocator("locators (not an object)");
            return out;
        }
        for (Map.Entry<String, Object> type : FileDocumentBuilder.<String, Object>asMapOf(raw).entrySet()) {
            String kind = type.getKey();
            if (kind.equals("text")) {
                continue;
            }
            if (kind.equals("paginated") == false
                && kind.equals("spatial") == false
                && kind.equals("temporal") == false
                && kind.equals("embedded") == false) {
                stats.dropLocator(kind);
                continue;
            }
            if (type.getValue() instanceof List<?> == false) {
                stats.dropLocator(kind + " (not a list)");
                continue;
            }
            List<Map<String, Object>> mapped = new ArrayList<>();
            for (Object entry : (List<?>) type.getValue()) {
                if (entry instanceof Map<?, ?> == false) {
                    stats.dropLocator(kind + " (entry not an object)");
                    continue;
                }
                Map<String, Object> m = mapLocator(kind, asMapOf(entry), stats);
                if (m != null) {
                    mapped.add(m);
                }
            }
            if (mapped.isEmpty() == false) {
                out.put(kind, mapped);
            }
        }
        return out;
    }

    /** One locator entry of a known type; null (and counted) if a required key is missing or malformed. */
    @Nullable
    private static Map<String, Object> mapLocator(String kind, Map<String, Object> in, ChunkStats stats) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            Object mapped = switch (kind + "." + key) {
                case "paginated.page" -> integral(v) instanceof Long page && page >= 1 && page <= Integer.MAX_VALUE
                    ? page.intValue()
                    : null;
                case "temporal.start_ms", "temporal.end_ms" -> integral(v) instanceof Long ms && ms >= 0 ? ms : null;
                case "paginated.bbox", "spatial.bbox" -> bbox(v);
                case "spatial.label", "embedded.name" -> v instanceof String str ? str : null;
                case "embedded.id_path" -> v instanceof String str && str.isEmpty() == false ? str : null;
                default -> {
                    stats.dropLocator(kind + "." + key);
                    yield null;
                }
            };
            if (mapped != null) {
                out.put(key, mapped);
            } else if (v != null && isKnownKey(kind, key)) {
                stats.dropLocator(kind + "." + key + " (malformed)");
            }
        }
        boolean complete = switch (kind) {
            case "paginated" -> out.containsKey("page");
            case "temporal" -> out.containsKey("start_ms")
                && out.containsKey("end_ms")
                && (long) out.get("start_ms") <= (long) out.get("end_ms");
            case "embedded" -> out.containsKey("id_path");
            case "spatial" -> out.isEmpty() == false;
            default -> throw new IllegalStateException("unexpected locator type [" + kind + "]");
        };
        if (complete == false) {
            stats.dropLocator(kind + " (incomplete entry)");
            return null;
        }
        return out;
    }

    private static boolean isKnownKey(String kind, String key) {
        return switch (kind) {
            case "paginated" -> key.equals("page") || key.equals("bbox");
            case "spatial" -> key.equals("bbox") || key.equals("label");
            case "temporal" -> key.equals("start_ms") || key.equals("end_ms");
            case "embedded" -> key.equals("id_path") || key.equals("name");
            default -> false;
        };
    }

    /** {@code [x0, y0, x1, y1]} of finite numbers, else null. */
    @Nullable
    private static List<Double> bbox(@Nullable Object v) {
        return numbers(v, 4);
    }

    /** {@code v} as a list of {@code size} finite numbers, else null. */
    @Nullable
    private static List<Double> numbers(@Nullable Object v, int size) {
        if (v instanceof String base64) {
            float[] floats = decodeBase64Vector(base64);
            if (floats == null || floats.length != size) {
                return null;
            }
            List<Double> out = new ArrayList<>(size);
            for (float f : floats) {
                if (Float.isFinite(f) == false) {
                    return null;
                }
                out.add((double) f);
            }
            return out;
        }
        if (v instanceof List<?> l && l.size() == size) {
            List<Double> out = new ArrayList<>(size);
            for (Object o : l) {
                if (o instanceof Number n && Double.isFinite(n.doubleValue())) {
                    out.add(n.doubleValue());
                } else {
                    return null;
                }
            }
            return out;
        }
        return null;
    }

    /**
     * A vector sent as base64 of big-endian 32-bit floats, the encoding {@code dense_vector} accepts; null if it is not that.
     */
    @Nullable
    static float[] decodeBase64Vector(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (bytes.length == 0 || bytes.length % Float.BYTES != 0) {
            return null;
        }
        float[] floats = new float[bytes.length / Float.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).asFloatBuffer().get(floats);
        return floats;
    }

    /** A JSON integer (or an integral float) as a long; null for anything else. */
    @Nullable
    static Long integral(@Nullable Object v) {
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) < 9.0e15) {
                return (long) d;
            }
        }
        return null;
    }

    /** {@code "/2/5"} to {@code [2, 5]}; empty segments ignored, so {@code ""} is the empty key. */
    static List<Integer> pathKey(String idPath) {
        List<Integer> key = new ArrayList<>();
        for (String p : idPath.split("/")) {
            if (p.isEmpty() == false) {
                key.add(Integer.parseInt(p));
            }
        }
        return key;
    }

    /** Lexicographic, a prefix sorts first (Python tuple order). */
    static int comparePathKeys(List<Integer> a, List<Integer> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = Integer.compare(a.get(i), b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    /** Python {@code int(v)} for the JSON types; null where Python raises TypeError/ValueError. */
    @Nullable
    static Integer toPyInt(@Nullable Object v) {
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) == false || d >= 2147483648.0 || d <= -2147483649.0) {
                return null;
            }
            return (int) d;
        }
        if (v instanceof Number n) {
            long l = n.longValue();
            return l == (int) l ? (int) l : null;
        }
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String idPath(Map<String, Object> d) {
        return (String) d.get("id_path");
    }

    private static Map<String, Object> first(Object list) {
        if (list instanceof List<?> l && l.isEmpty() == false && l.get(0) != null) {
            return asMap(l.get(0));
        }
        return Map.of();
    }

    /** Python truthiness of a parsed JSON value. */
    private static boolean truthy(@Nullable Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s) {
            return s.isEmpty() == false;
        }
        if (o instanceof Collection<?> c) {
            return c.isEmpty() == false;
        }
        if (o instanceof Map<?, ?> m) {
            return m.isEmpty() == false;
        }
        if (o instanceof Number n) {
            return n.doubleValue() != 0;
        }
        return true;
    }

    /** Python {@code str.strip() == ""}. */
    private static boolean isPyBlank(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch) == false && Character.isSpaceChar(ch) == false && ch != '\u0085') {
                return false;
            }
        }
        return true;
    }

    /** Python {@code str()} of a parsed JSON scalar. */
    private static String pyStr(@Nullable Object o) {
        if (o == null) {
            return "None";
        }
        if (o instanceof Boolean b) {
            return b ? "True" : "False";
        }
        return o.toString();
    }

    private static String stringOrEmpty(@Nullable Object o) {
        return o == null ? "" : o.toString();
    }

    private static String truncateCodePoints(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static <K, V> Map<K, V> asMapOf(Object o) {
        return (Map<K, V>) o;
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> asList(@Nullable Object o) {
        return o == null ? new ArrayList<>() : (List<T>) o;
    }
}
