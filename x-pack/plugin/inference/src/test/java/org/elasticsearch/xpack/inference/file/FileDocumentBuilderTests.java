/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.test.ESTestCase;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Covers the cluster-free behaviour of document building: strategies, semantic chunks in {@code _inference_fields}, chunk
 * validation, locator mapping, flatten offset shifting (UTF-16), page_count coercion, warnings by id_path, omitted fields and
 * file info.
 */
public class FileDocumentBuilderTests extends ESTestCase {

    private static final String MODEL = "dummy-8";
    private static final int DIMS = 8;
    private static final String INFERENCE_ID = "doc-ai-embeddings";
    private static final List<Double> VEC = Collections.nCopies(DIMS, 0.5);
    private static final FileSource DATA = new FileSource("ZGF0YQ==", null, "rec.docx");
    private static final Map<String, Object> MODEL_SETTINGS = Map.of(
        "task_type",
        "text_embedding",
        "dimensions",
        DIMS,
        "similarity",
        "cosine",
        "element_type",
        "float"
    );

    /** A chunk as the wrapper emits it: chunk-level offsets, non-locator fields the builder must not forward, a vector. */
    private static Map<String, Object> textChunk(int start, int end) {
        return Map.of(
            "start_offset",
            start,
            "end_offset",
            end,
            "modality",
            "text",
            "producer",
            "dummy-text",
            "embeddings",
            Map.of(MODEL, VEC)
        );
    }

    private static Map<String, Object> semanticChunk(int start, int end) {
        return Map.of("start_offset", start, "end_offset", end, "embeddings", VEC);
    }

    private static Map<String, Object> doc(String idPath, String content, List<Map<String, Object>> chunks, Map<String, Object> extra) {
        Map<String, Object> d = new HashMap<>(extra);
        d.put("id_path", idPath);
        d.put("depth", FileDocumentBuilder.pathKey(idPath).size());
        d.put("resource_type", idPath.isEmpty() ? "container" : "attachment");
        d.put("content", content);
        d.put("chunks", chunks);
        d.put("metadata", Map.of("k", "v"));
        if (idPath.isEmpty() == false) {
            d.put("embedded_path", "/embed" + idPath.replace('/', '_') + ".txt");
        }
        return d;
    }

    private static ExtractionResult ext(List<Map<String, Object>> docs, List<Map<String, Object>> warnings) {
        return new ExtractionResult("ok", null, MODEL, DIMS, 42L, "abc", docs, warnings);
    }

    private static List<FileDocumentBuilder.BuiltDocument> build(ExtractionResult ext, AttachmentStrategy strategy) {
        return FileDocumentBuilder.build("rec", ext, DATA, strategy, Map.of(), Set.of(), INFERENCE_ID);
    }

    private static Map<String, Object> warning(String idPath, Object value) {
        Map<String, Object> w = new HashMap<>();
        w.put("id_path", idPath);
        w.put("key", "tk:warn");
        w.put("value", value);
        return w;
    }

    /** Attachments deliberately out of order; /10 must sort after /2. */
    private static List<Map<String, Object>> nested() {
        return List.of(
            doc("/10", "ten body", List.of(textChunk(0, 3)), Map.of()),
            doc("/2/5", "deep body", List.of(textChunk(0, 4)), Map.of()),
            doc("", "root body", List.of(textChunk(0, 4)), Map.of("title", "T", "page_count", "3", "name", "c.docx")),
            doc("/2", "two body", List.of(textChunk(0, 3)), Map.of())
        );
    }

    @SuppressWarnings("unchecked")
    private static <T> T get(Map<String, Object> m, String key) {
        return (T) m.get(key);
    }

    /** {@code _inference_fields.content.inference} of a built source. */
    private static Map<String, Object> inference(Map<String, Object> source) {
        Map<String, Object> fields = get(source, "_inference_fields");
        return get(get(fields, "content"), "inference");
    }

    private static List<Map<String, Object>> chunks(Map<String, Object> source) {
        return get(get(inference(source), "chunks"), "content");
    }

    public void testPathKeyOrder() {
        assertThat(FileDocumentBuilder.pathKey(""), equalTo(List.of()));
        assertThat(FileDocumentBuilder.pathKey("/2/5"), equalTo(List.of(2, 5)));
        assertTrue(FileDocumentBuilder.comparePathKeys(List.of(2), List.of(10)) < 0);
        assertTrue(FileDocumentBuilder.comparePathKeys(List.of(2), List.of(2, 5)) < 0);
        assertTrue(FileDocumentBuilder.comparePathKeys(List.of(2, 5), List.of(10)) < 0);
        assertTrue(FileDocumentBuilder.comparePathKeys(List.of(), List.of(1)) < 0);
    }

    public void testNoContainerYieldsNothing() {
        List<FileDocumentBuilder.BuiltDocument> out = FileDocumentBuilder.build(
            "f",
            ext(List.of(doc("/1", "x", List.of(), Map.of())), List.of()),
            DATA,
            AttachmentStrategy.SEPARATE,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        );
        assertTrue(out.isEmpty());
    }

    public void testSimpleContainer() {
        Map<String, Object> container = doc(
            "",
            "The zebracorn grazes at dawn.\n",
            List.of(textChunk(0, 30)),
            Map.of("title", "T", "author", "A", "language", "en")
        );
        List<FileDocumentBuilder.BuiltDocument> out = FileDocumentBuilder.build(
            "note-1",
            ext(List.of(container), List.of()),
            new FileSource("ZGF0YQ==", null, "note.txt"),
            randomFrom(AttachmentStrategy.values()),
            Map.of("tenant", "acme", "file_id", "ignored"),
            Set.of(),
            INFERENCE_ID
        );
        assertThat(out.size(), equalTo(1));
        FileDocumentBuilder.BuiltDocument b = out.get(0);
        assertThat(b.id(), equalTo("note-1"));
        assertThat(b.type(), equalTo("container"));
        assertThat(b.path(), equalTo(""));
        Map<String, Object> s = b.source();
        assertThat(s.get("tenant"), equalTo("acme"));
        assertThat(s.get("file_id"), equalTo("note-1"));
        assertThat(s.get("title"), equalTo("T"));
        assertThat(s.get("content"), equalTo("The zebracorn grazes at dawn.\n"));
        assertThat(s.get("parse_status"), equalTo("ok"));
        assertThat(s.get("depth"), equalTo(0));
        assertThat(s.get("resource_type"), equalTo("container"));
        assertThat(s.get("metadata"), equalTo(Map.of("k", "v")));
        assertThat(s.get("file"), equalTo(Map.of("name", "note.txt", "size", 42L, "sha256", "abc")));
        assertThat(s, not(hasKey("container_id")));
        assertThat(s, not(hasKey("warnings")));
        assertThat(s, not(hasKey("page_count")));
        assertThat(s, not(hasKey("chunks")));
        assertThat(
            s.get("_inference_fields"),
            equalTo(
                Map.of(
                    "content",
                    Map.of(
                        "inference",
                        Map.of(
                            "inference_id",
                            INFERENCE_ID,
                            "model_settings",
                            MODEL_SETTINGS,
                            "chunks",
                            Map.of("content", List.of(semanticChunk(0, 30)))
                        )
                    )
                )
            )
        );
        assertThat(b.warnings(), equalTo(List.of()));
        // caller fields first, core fields after (prototype dict order)
        assertThat(List.copyOf(s.keySet()).subList(0, 2), containsInAnyOrder("tenant", "file_id"));
    }

    public void testPageCountCoercion() {
        Map<Object, Integer> cases = new HashMap<>();
        cases.put("3", 3);
        cases.put(" 4 ", 4);
        cases.put(List.of("7", "8"), 7);
        cases.put(2.9, 2);
        cases.put(true, 1);
        cases.put(5L, 5);
        cases.put("x", null);
        cases.put("5.0", null);
        cases.put(List.of(), null);
        cases.put(Map.of(), null);
        for (Map.Entry<Object, Integer> c : cases.entrySet()) {
            Map<String, Object> container = doc("", "c", List.of(), Map.of("page_count", c.getKey()));
            Map<String, Object> s = FileDocumentBuilder.build(
                "f",
                ext(List.of(container), List.of()),
                DATA,
                AttachmentStrategy.SKIP,
                Map.of(),
                Set.of(),
                INFERENCE_ID
            ).get(0).source();
            if (c.getValue() == null) {
                assertThat(String.valueOf(c.getKey()), s, not(hasKey("page_count")));
            } else {
                assertThat(String.valueOf(c.getKey()), s.get("page_count"), equalTo(c.getValue()));
            }
        }
        Map<String, Object> nullPageCount = doc("", "c", List.of(), Map.of());
        nullPageCount.put("page_count", null);
        nullPageCount.put("author", null);
        Map<String, Object> s = FileDocumentBuilder.build(
            "f",
            ext(List.of(nullPageCount), List.of()),
            DATA,
            AttachmentStrategy.SKIP,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        ).get(0).source();
        assertThat(s, not(hasKey("page_count")));
        assertThat(s, hasKey("author"));
        assertThat(s.get("author"), nullValue());
    }

    public void testSeparate() {
        List<Map<String, Object>> warnings = List.of(warning("", "root w"), warning("/2/5", "deep w"), warning("/2/5", "deep w2"));
        List<FileDocumentBuilder.BuiltDocument> out = FileDocumentBuilder.build(
            "rec",
            ext(nested(), warnings),
            DATA,
            AttachmentStrategy.SEPARATE,
            Map.of("tenant", "acme"),
            Set.of(),
            INFERENCE_ID
        );
        assertThat(out.stream().map(FileDocumentBuilder.BuiltDocument::id).toList(), contains("rec", "rec/2", "rec/2/5", "rec/10"));
        assertThat(
            out.stream().map(FileDocumentBuilder.BuiltDocument::type).toList(),
            contains("container", "attachment", "attachment", "attachment")
        );
        assertThat(out.get(2).path(), equalTo("/embed_2_5.txt"));
        for (FileDocumentBuilder.BuiltDocument b : out) {
            assertThat(b.source().get("tenant"), equalTo("acme"));
            assertThat(b.source().get("file_id"), equalTo("rec"));
            assertThat(get(b.source(), "file"), equalTo(Map.of("name", "rec.docx", "size", 42L, "sha256", "abc")));
        }
        Map<String, Object> root = out.get(0).source();
        assertThat(root.get("warnings"), equalTo(List.of("tk:warn: root w")));
        assertThat(root.get("page_count"), equalTo(3));
        assertThat(root.get("content"), equalTo("root body"));

        Map<String, Object> deep = out.get(2).source();
        assertThat(deep.get("container_id"), equalTo("rec"));
        assertThat(deep.get("embedded_path"), equalTo("/embed_2_5.txt"));
        assertThat(deep.get("embedded_id_path"), equalTo("/2/5"));
        assertThat(deep.get("depth"), equalTo(2));
        assertThat(deep.get("content"), equalTo("deep body"));
        assertThat(deep.get("warnings"), equalTo(List.of("tk:warn: deep w", "tk:warn: deep w2")));
        assertThat(deep, not(hasKey("title")));
        // separate: offsets index into the attachment's own content, no embedded locator on its chunks
        assertThat(chunks(deep), equalTo(List.of(semanticChunk(0, 4))));
        for (FileDocumentBuilder.BuiltDocument b : out) {
            assertThat(inference(b.source()).get("model_settings"), equalTo(MODEL_SETTINGS));
            assertThat(chunks(b.source()).size(), equalTo(1));
        }
        assertThat(out.get(1).source(), not(hasKey("warnings")));
    }

    public void testSkip() {
        List<FileDocumentBuilder.BuiltDocument> out = FileDocumentBuilder.build(
            "rec",
            ext(nested(), List.of(warning("/2", "w"))),
            DATA,
            AttachmentStrategy.SKIP,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        );
        assertThat(out.size(), equalTo(1));
        assertThat(out.get(0).source().get("content"), equalTo("root body"));
        assertThat(out.get(0).source(), not(hasKey("warnings")));
    }

    public void testFlatten() {
        // container content has a supplementary character: offsets are UTF-16 code units, as String#length counts
        String rootContent = "root 😀 body";
        Map<String, Object> container = doc("", rootContent, List.of(textChunk(0, 4), textChunk(8, 12)), Map.of());
        assertThat(rootContent.substring(8, 12), equalTo("body"));
        Map<String, Object> inlineChunk = Map.of(
            "start_offset",
            0,
            "end_offset",
            3,
            "locators",
            Map.of("embedded", List.of(Map.of("id_path", "/1/9"))),
            "text",
            "ocr",
            "embeddings",
            Map.of(MODEL, VEC)
        );
        Map<String, Object> a1 = doc("/1", "  alpha beta", List.of(textChunk(2, 7), inlineChunk), Map.of("name", "a.txt"));
        Map<String, Object> emptyA = doc("/2", " \n \t", List.of(), Map.of());
        Map<String, Object> a3 = doc("/3", "gamma", List.of(), Map.of("name", "g.txt"));
        a3.remove("embedded_path");
        Map<String, Object> a4 = doc("/4", "", List.of(textChunk(0, 0)), Map.of());
        a4.put("embedded_path", null);
        List<Map<String, Object>> warnings = List.of(warning("/1", "one"), warning("/2", "dropped"), warning("", "root"));

        List<FileDocumentBuilder.BuiltDocument> out = build(
            ext(List.of(a4, emptyA, a3, a1, container), warnings),
            AttachmentStrategy.FLATTEN
        );
        assertThat(out.size(), equalTo(1));
        Map<String, Object> s = out.get(0).source();
        String content = get(s, "content");
        assertThat(
            content,
            equalTo(
                rootContent
                    + "\n\n---\n\n## Attachment: /embed_1.txt\n\n  alpha beta"
                    + "\n\n---\n\n## Attachment: g.txt\n\ngamma"
                    + "\n\n---\n\n## Attachment: /4\n\n"
            )
        );
        assertThat(s.get("warnings"), equalTo(List.of("tk:warn: root", "/1 tk:warn: one")));
        assertThat(s, not(hasKey("container_id")));

        List<Map<String, Object>> chunks = chunks(s);
        assertThat(chunks.size(), equalTo(3));
        assertThat(content.substring((int) chunks.get(0).get("start_offset"), (int) chunks.get(0).get("end_offset")), equalTo("root"));
        assertThat(content.substring((int) chunks.get(1).get("start_offset"), (int) chunks.get(1).get("end_offset")), equalTo("body"));
        assertThat(chunks.get(0), not(hasKey("locators")));

        Map<String, Object> alpha = chunks.get(2);
        assertThat(content.substring((int) alpha.get("start_offset"), (int) alpha.get("end_offset")), equalTo("alpha"));
        assertThat(alpha.get("locators"), equalTo(Map.of("embedded", List.of(Map.of("id_path", "/1", "name", "a.txt")))));
        // the inline chunk (own text) and the empty /4 chunk (0, 0) are not semantic chunks
        assertThat(
            out.get(0).warnings(),
            equalTo(
                List.of(
                    "chunks not stored as semantic chunks: 1 with their own text (inline resource, text not in content), "
                        + "0 without a usable vector, 1 with offsets outside content"
                )
            )
        );
    }

    public void testSkippedChunks() {
        String content = "0123456789";
        Map<String, Object> missingOffsets = new HashMap<>(textChunk(0, 1));
        missingOffsets.remove("end_offset");
        Map<String, Object> noEmbeddings = new HashMap<>(textChunk(0, 1));
        noEmbeddings.remove("embeddings");
        Map<String, Object> otherModel = new HashMap<>(textChunk(0, 1));
        otherModel.put("embeddings", Map.of("other-model", VEC));
        Map<String, Object> wrongDims = new HashMap<>(textChunk(0, 1));
        wrongDims.put("embeddings", Map.of(MODEL, List.of(1.0, 2.0)));
        Map<String, Object> zero = new HashMap<>(textChunk(0, 1));
        zero.put("embeddings", Map.of(MODEL, Collections.nCopies(DIMS, 0.0)));
        Map<String, Object> nan = new HashMap<>(textChunk(0, 1));
        List<Double> nanVec = new ArrayList<>(VEC);
        nanVec.set(3, Double.NaN);
        nan.put("embeddings", Map.of(MODEL, nanVec));
        Map<String, Object> ownText = new HashMap<>(textChunk(0, 1));
        ownText.put("text", "x");
        Map<String, Object> fractional = new HashMap<>(textChunk(0, 1));
        fractional.put("end_offset", 1.5);
        List<Map<String, Object>> in = List.of(
            textChunk(0, 10),
            textChunk(-1, 3),
            textChunk(4, 4),
            textChunk(5, 2),
            textChunk(9, 11),
            missingOffsets,
            fractional,
            noEmbeddings,
            otherModel,
            wrongDims,
            zero,
            nan,
            ownText
        );
        FileDocumentBuilder.BuiltDocument b = build(ext(List.of(doc("", content, in, Map.of())), List.of()), AttachmentStrategy.SKIP).get(
            0
        );
        assertThat(chunks(b.source()), equalTo(List.of(semanticChunk(0, 10))));
        assertThat(
            b.warnings(),
            equalTo(
                List.of(
                    "chunks not stored as semantic chunks: 1 with their own text (inline resource, text not in content), "
                        + "5 without a usable vector, 6 with offsets outside content"
                )
            )
        );
    }

    public void testLegacyTextLocatorOffsets() {
        Map<String, Object> legacy = Map.of(
            "locators",
            Map.of("text", List.of(Map.of("start_offset", 2, "end_offset", 5))),
            "embeddings",
            Map.of(MODEL, VEC)
        );
        Map<String, Object> s = build(ext(List.of(doc("", "abcdefg", List.of(legacy), Map.of())), List.of()), AttachmentStrategy.SKIP).get(
            0
        ).source();
        // the text locator is the offsets; it is never written as locators.text
        assertThat(chunks(s), equalTo(List.of(semanticChunk(2, 5))));
    }

    public void testLocatorMapping() {
        Map<String, Object> locators = new LinkedHashMap<>();
        locators.put("text", List.of(Map.of("start_offset", 0, "end_offset", 1)));
        locators.put("paginated", List.of(Map.of("page", 3, "bbox", List.of(0.1, 0.2, 0.3, 0.4), "rotation", 90), Map.of("page", 0)));
        locators.put("spatial", List.of(Map.of("bbox", List.of(0, 0, 1, 1), "label", "figure"), Map.of("bbox", List.of(1, 2))));
        locators.put("temporal", List.of(Map.of("start_ms", 1000, "end_ms", 4500.0), Map.of("start_ms", 5, "end_ms", 1)));
        locators.put("embedded", List.of(Map.of("id_path", "/2", "name", "x.png"), Map.of("name", "no-id")));
        locators.put("slide", List.of(Map.of("slide", 2)));
        locators.put("sheet", "Sheet1");
        FileDocumentBuilder.ChunkStats stats = new FileDocumentBuilder.ChunkStats();
        Map<String, Object> out = FileDocumentBuilder.mapLocators(locators, stats);
        assertThat(
            out,
            equalTo(
                Map.of(
                    "paginated",
                    List.of(Map.of("page", 3, "bbox", List.of(0.1, 0.2, 0.3, 0.4))),
                    "spatial",
                    List.of(Map.of("bbox", List.of(0.0, 0.0, 1.0, 1.0), "label", "figure")),
                    "temporal",
                    List.of(Map.of("start_ms", 1000L, "end_ms", 4500L)),
                    "embedded",
                    List.of(Map.of("id_path", "/2", "name", "x.png"))
                )
            )
        );
        assertThat(out, not(hasKey("text")));
        assertThat(
            stats.droppedLocators,
            equalTo(
                Map.of(
                    "embedded (incomplete entry)",
                    1,
                    "paginated (incomplete entry)",
                    1,
                    "paginated.page (malformed)",
                    1,
                    "paginated.rotation",
                    1,
                    "sheet",
                    1,
                    "slide",
                    1,
                    "spatial (incomplete entry)",
                    1,
                    "spatial.bbox (malformed)",
                    1,
                    "temporal (incomplete entry)",
                    1
                )
            )
        );
        assertThat(FileDocumentBuilder.mapLocators(null, stats), equalTo(Map.of()));

        // and on a chunk: mapped locators travel with the semantic chunk, the drop is reported once per document
        Map<String, Object> chunk = new HashMap<>(textChunk(0, 1));
        chunk.put("locators", locators);
        FileDocumentBuilder.BuiltDocument b = build(
            ext(List.of(doc("", "ab", List.of(chunk), Map.of())), List.of()),
            AttachmentStrategy.SKIP
        ).get(0);
        assertThat(chunks(b.source()).get(0).get("locators"), equalTo(out));
        assertThat(b.warnings().size(), equalTo(1));
        assertTrue(b.warnings().get(0).startsWith("chunk locator data outside the schema dropped: {"));
    }

    /** Vectors arrive as base64 of big-endian 32-bit floats; anything else that is a string is not a vector. */
    public void testBase64Vectors() {
        ByteBuffer buffer = ByteBuffer.allocate(DIMS * Float.BYTES).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < DIMS; i++) {
            buffer.putFloat(0.5f);
        }
        String base64 = Base64.getEncoder().encodeToString(buffer.array());
        Map<String, Object> good = Map.of("start_offset", 0, "end_offset", 3, "embeddings", Map.of(MODEL, base64));
        Map<String, Object> notBase64 = Map.of("start_offset", 3, "end_offset", 6, "embeddings", Map.of(MODEL, "not base64!"));
        Map<String, Object> wrongLength = Map.of("start_offset", 6, "end_offset", 9, "embeddings", Map.of(MODEL, base64.substring(0, 8)));
        Map<String, Object> container = doc("", "abcdefghi", List.of(good, notBase64, wrongLength), Map.of());

        // no embedding_dimensions in the response: taken from the first decodable vector
        ExtractionResult noDims = new ExtractionResult("ok", null, MODEL, null, 1L, "x", List.of(container), List.of());
        Map<String, Object> s = build(noDims, AttachmentStrategy.SKIP).get(0).source();

        assertThat(inference(s).get("model_settings"), equalTo(MODEL_SETTINGS));
        assertThat(chunks(s), equalTo(List.of(semanticChunk(0, 3))));
    }

    public void testDimensionsFallBackToVectorLength() {
        Map<String, Object> container = doc("", "abc", List.of(textChunk(0, 3)), Map.of());
        ExtractionResult noDims = new ExtractionResult("ok", null, MODEL, null, 1L, "x", List.of(container), List.of());
        Map<String, Object> s = build(noDims, AttachmentStrategy.SKIP).get(0).source();
        assertThat(inference(s).get("model_settings"), equalTo(MODEL_SETTINGS));
        assertThat(chunks(s).size(), equalTo(1));
    }

    public void testNoVectorsStillWritesInferenceFields() {
        Map<String, Object> noVec = Map.of("start_offset", 0, "end_offset", 3);
        Map<String, Object> container = doc("", "abc", List.of(noVec), Map.of());
        ExtractionResult none = new ExtractionResult("ok", null, null, null, 1L, "x", List.of(container), List.of());
        FileDocumentBuilder.BuiltDocument b = build(none, AttachmentStrategy.SKIP).get(0);
        // without _inference_fields Elasticsearch would run inference on content itself
        assertThat(inference(b.source()), equalTo(Map.of("inference_id", INFERENCE_ID, "chunks", Map.of("content", List.of()))));
        assertThat(b.warnings().size(), equalTo(1));
    }

    public void testNoSemanticContent() {
        for (AttachmentStrategy strategy : AttachmentStrategy.values()) {
            for (FileDocumentBuilder.BuiltDocument b : FileDocumentBuilder.build(
                "rec",
                ext(nested(), List.of()),
                DATA,
                strategy,
                Map.of(),
                Set.of(),
                null
            )) {
                assertThat(b.source(), not(hasKey("_inference_fields")));
                assertThat(b.source(), hasKey("content"));
            }
            for (FileDocumentBuilder.BuiltDocument b : FileDocumentBuilder.build(
                "rec",
                ext(nested(), List.of()),
                DATA,
                strategy,
                Map.of(),
                Set.of("content"),
                INFERENCE_ID
            )) {
                assertThat(b.source(), not(hasKey("_inference_fields")));
                assertThat(b.source(), not(hasKey("content")));
            }
        }
    }

    public void testOmitFields() {
        for (AttachmentStrategy strategy : AttachmentStrategy.values()) {
            List<FileDocumentBuilder.BuiltDocument> out = FileDocumentBuilder.build(
                "rec",
                ext(nested(), List.of(warning("/2", "w"))),
                DATA,
                strategy,
                Map.of("title", "caller"),
                Set.of("title", "warnings", "metadata"),
                INFERENCE_ID
            );
            for (FileDocumentBuilder.BuiltDocument b : out) {
                assertThat(strategy.toString(), b.source(), not(hasKey("title")));
                assertThat(strategy.toString(), b.source(), not(hasKey("warnings")));
                assertThat(strategy.toString(), b.source(), not(hasKey("metadata")));
                assertThat(strategy.toString(), b.source(), hasKey("content"));
            }
        }
    }

    public void testFileInfo() {
        Map<String, Object> container = doc("", "c", List.of(), Map.of("name", "inner.pdf"));
        ExtractionResult e = new ExtractionResult("partial", null, null, null, null, null, List.of(container), List.of());

        Map<String, Object> s = FileDocumentBuilder.build(
            "f",
            e,
            new FileSource("ZA==", null, null),
            AttachmentStrategy.SKIP,
            null,
            null,
            INFERENCE_ID
        ).get(0).source();
        assertThat(s.get("file"), equalTo(Map.of("name", "inner.pdf")));
        assertThat(s.get("parse_status"), equalTo("partial"));

        s = FileDocumentBuilder.build(
            "f",
            e,
            new FileSource(null, "https://h/dir/a.pdf", null),
            AttachmentStrategy.SKIP,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        ).get(0).source();
        assertThat(s.get("file"), equalTo(Map.of("name", "inner.pdf", "source_uri", "https://h/dir/a.pdf")));

        Map<String, Object> unnamed = doc("", "c", List.of(), Map.of());
        e = new ExtractionResult("ok", null, null, null, null, null, List.of(unnamed), List.of());
        s = FileDocumentBuilder.build(
            "f",
            e,
            new FileSource(null, "https://h/dir/a.pdf", ""),
            AttachmentStrategy.SKIP,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        ).get(0).source();
        assertThat(s.get("file"), equalTo(Map.of("name", "a.pdf", "source_uri", "https://h/dir/a.pdf")));
    }

    public void testWarningFormatting() {
        Map<String, Object> noPath = new HashMap<>();
        noPath.put("key", "empty_input");
        noPath.put("value", null);
        List<Map<String, Object>> warnings = List.of(noPath, warning("", "x".repeat(2000)));
        Map<String, Object> s = FileDocumentBuilder.build(
            "f",
            ext(List.of(doc("", "c", List.of(), Map.of())), warnings),
            DATA,
            AttachmentStrategy.SEPARATE,
            Map.of(),
            Set.of(),
            INFERENCE_ID
        ).get(0).source();
        List<String> w = get(s, "warnings");
        assertThat(w.get(0), equalTo("empty_input: None"));
        assertThat(w.get(1).length(), equalTo(FileDocumentBuilder.MAX_WARNING_CHARS));
        assertTrue(w.get(1).startsWith("tk:warn: xxx"));
    }
}
