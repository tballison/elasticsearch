/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.core.inference.results;

import org.elasticsearch.TransportVersion;
import org.elasticsearch.common.Strings;
import org.elasticsearch.common.io.stream.Writeable;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xpack.core.ml.AbstractChunkedBWCSerializationTestCase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.is;

public class DocumentExtractionResultsTests extends AbstractChunkedBWCSerializationTestCase<DocumentExtractionResults> {

    public void testToXContent_CreatesTheRightFormatForASingleResult() {
        var result = new DocumentExtractionResults(
            List.of(new DocumentExtractionResults.Result("# Annual Report 2025", "markdown", Map.of("title", "Annual Report 2025")))
        );

        assertThat(
            result.asMap(),
            is(
                Map.of(
                    DocumentExtractionResults.DOCUMENT_EXTRACTION,
                    List.of(
                        Map.of(
                            DocumentExtractionResults.Result.CONTENT,
                            "# Annual Report 2025",
                            DocumentExtractionResults.Result.FORMAT,
                            "markdown",
                            DocumentExtractionResults.Result.METADATA,
                            Map.of("title", "Annual Report 2025")
                        )
                    )
                )
            )
        );

        String xContentResult = Strings.toTruncatedString(result, true, true);
        assertThat(xContentResult, is("""
            {
              "document_extraction" : [
                {
                  "content" : "# Annual Report 2025",
                  "format" : "markdown",
                  "metadata" : {
                    "title" : "Annual Report 2025"
                  }
                }
              ]
            }"""));
    }

    public void testToXContent_WithoutMetadata_OmitsMetadataField() {
        var result = new DocumentExtractionResults(List.of(new DocumentExtractionResults.Result("some content", "text", null)));

        assertThat(
            result.asMap(),
            is(
                Map.of(
                    DocumentExtractionResults.DOCUMENT_EXTRACTION,
                    List.of(
                        Map.of(DocumentExtractionResults.Result.CONTENT, "some content", DocumentExtractionResults.Result.FORMAT, "text")
                    )
                )
            )
        );

        String xContentResult = Strings.toTruncatedString(result, true, true);
        assertThat(xContentResult, is("""
            {
              "document_extraction" : [
                {
                  "content" : "some content",
                  "format" : "text"
                }
              ]
            }"""));
    }

    public void testResult_PredictedValue_ReturnsContent() {
        var result = new DocumentExtractionResults.Result("some content", "markdown", Map.of());
        assertThat(result.predictedValue(), is("some content"));
    }

    @Override
    protected Writeable.Reader<DocumentExtractionResults> instanceReader() {
        return DocumentExtractionResults::new;
    }

    @Override
    protected DocumentExtractionResults createTestInstance() {
        return createRandomResults();
    }

    public static DocumentExtractionResults createRandomResults() {
        return new DocumentExtractionResults(randomList(0, 10, DocumentExtractionResultsTests::createRandomResult));
    }

    private static DocumentExtractionResults.Result createRandomResult() {
        return createRandomResult(randomBoolean());
    }

    private static DocumentExtractionResults.Result createRandomResult(boolean withAttachments) {
        Map<String, Object> metadata = randomBoolean() ? Map.of() : Map.of(randomAlphanumericOfLength(8), randomAlphanumericOfLength(8));
        if (randomBoolean()) {
            return new DocumentExtractionResults.Result(
                randomAlphaOfLengthBetween(1, 100),
                randomFrom("markdown", "text", "html"),
                metadata
            );
        }
        return new DocumentExtractionResults.Result(
            randomAlphaOfLengthBetween(1, 100),
            randomFrom("markdown", "text", "html"),
            metadata,
            randomBoolean() ? null : randomAlphanumericOfLength(8),
            randomBoolean() ? null : randomIntBetween(1, 4096),
            randomList(0, 3, DocumentExtractionResultsTests::createRandomChunk),
            withAttachments ? randomList(0, 3, () -> createRandomResult(false)) : List.of(),
            randomBoolean() ? null : randomAlphanumericOfLength(8),
            randomBoolean() ? null : randomFrom("ok", "partial", "failed")
        );
    }

    private static Map<String, Object> createRandomChunk() {
        int start = randomIntBetween(0, 1000);
        return Map.of(
            "start_offset",
            start,
            "end_offset",
            start + randomIntBetween(1, 1000),
            "modality",
            "text",
            "locators",
            Map.of("paginated", List.of(Map.of("page", randomIntBetween(1, 100))))
        );
    }

    @Override
    protected DocumentExtractionResults mutateInstance(DocumentExtractionResults instance) throws IOException {
        var results = new ArrayList<>(instance.results());
        results.add(createRandomResult());
        return new DocumentExtractionResults(results);
    }

    @Override
    protected DocumentExtractionResults mutateInstanceForVersion(DocumentExtractionResults instance, TransportVersion version) {
        if (version.supports(TransportVersion.fromName("inference_api_document_extraction_chunks"))) {
            return instance;
        }
        // older versions know content, format and metadata only
        return new DocumentExtractionResults(
            instance.results().stream().map(r -> new DocumentExtractionResults.Result(r.content(), r.format(), r.metadata())).toList()
        );
    }

    public void testToXContent_WithChunksAndAttachments() {
        var failed = new DocumentExtractionResults.Result(
            "",
            "markdown",
            Map.of("path", "/2"),
            null,
            null,
            null,
            null,
            "encrypted document",
            "failed"
        );
        var result = new DocumentExtractionResults(
            List.of(
                new DocumentExtractionResults.Result(
                    "some content",
                    "markdown",
                    null,
                    "a-model",
                    3,
                    List.of(Map.of("start_offset", 0, "end_offset", 4)),
                    List.of(failed),
                    null,
                    "partial"
                )
            )
        );

        assertThat(
            result.asMap(),
            is(
                Map.of(
                    "document_extraction",
                    List.of(
                        Map.of(
                            "content",
                            "some content",
                            "format",
                            "markdown",
                            "embedding_model",
                            "a-model",
                            "embedding_dimensions",
                            3,
                            "chunks",
                            List.of(Map.of("start_offset", 0, "end_offset", 4)),
                            "status",
                            "partial",
                            "attachments",
                            List.of(
                                Map.of(
                                    "content",
                                    "",
                                    "format",
                                    "markdown",
                                    "metadata",
                                    Map.of("path", "/2"),
                                    "error",
                                    "encrypted document",
                                    "status",
                                    "failed"
                                )
                            )
                        )
                    )
                )
            )
        );
    }

    @Override
    protected DocumentExtractionResults doParseInstance(XContentParser parser) throws IOException {
        return DocumentExtractionResults.createParser(false).apply(parser, null);
    }
}
