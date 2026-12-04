/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.core.inference.results;

import org.elasticsearch.TransportVersion;
import org.elasticsearch.common.io.stream.StreamInput;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.common.io.stream.Writeable;
import org.elasticsearch.common.xcontent.ChunkedToXContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.inference.InferenceResults;
import org.elasticsearch.inference.InferenceServiceResults;
import org.elasticsearch.xcontent.ConstructingObjectParser;
import org.elasticsearch.xcontent.ObjectParser;
import org.elasticsearch.xcontent.ParseField;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.elasticsearch.xcontent.ConstructingObjectParser.constructorArg;
import static org.elasticsearch.xcontent.ConstructingObjectParser.optionalConstructorArg;

/**
 * Writes a document extraction result in the following json format:
 * <pre>
 * {
 *   "document_extraction": [
 *     {
 *       "content": "# Annual Report 2025\n\n...",
 *       "format": "markdown",
 *       "metadata": {
 *         "title": "Annual Report 2025"
 *       }
 *     }
 *   ]
 * }
 * </pre>
 * The {@code content} and {@code format} fields are common across providers, while the {@code metadata} object contains
 * provider-specific fields and is omitted when a provider does not return any metadata.
 */
public record DocumentExtractionResults(List<Result> results) implements InferenceServiceResults {

    public static final String NAME = "document_extraction_service_results";
    public static final String DOCUMENT_EXTRACTION = "document_extraction";

    public static ConstructingObjectParser<DocumentExtractionResults, Void> createParser(boolean ignoreUnknownFields) {
        @SuppressWarnings("unchecked")
        ConstructingObjectParser<DocumentExtractionResults, Void> parser = new ConstructingObjectParser<>(
            "document_extraction_results",
            ignoreUnknownFields,
            a -> new DocumentExtractionResults((List<Result>) a[0])
        );
        parser.declareObjectArray(
            constructorArg(),
            (p, c) -> Result.createParser(ignoreUnknownFields).apply(p, c),
            new ParseField(DOCUMENT_EXTRACTION)
        );
        return parser;
    }

    public DocumentExtractionResults(StreamInput in) throws IOException {
        this(in.readCollectionAsList(Result::new));
    }

    @Override
    public Iterator<? extends ToXContent> toXContentChunked(ToXContent.Params params) {
        return ChunkedToXContentHelper.array(DOCUMENT_EXTRACTION, results.iterator());
    }

    @Override
    public void writeTo(StreamOutput out) throws IOException {
        out.writeCollection(results);
    }

    @Override
    public String getWriteableName() {
        return NAME;
    }

    @Override
    public List<? extends InferenceResults> transformToCoordinationFormat() {
        return results;
    }

    @Override
    public Map<String, Object> asMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(DOCUMENT_EXTRACTION, results.stream().map(Result::asMap).collect(Collectors.toList()));

        return map;
    }

    /**
     * The extracted content of a single input document.
     * <p>
     * {@code content}, {@code format} and {@code metadata} are what every provider returns. The other fields are optional additions
     * for providers that also chunk and embed the document, or that extract the files embedded in it; they are left out of the
     * response when the provider did not return them.
     *
     * @param content             The extracted document content
     * @param format              The format of the extracted content, e.g. {@code markdown}
     * @param metadata            Provider-specific metadata about the extracted document, or an empty map if the provider did not
     *                            return any
     * @param embeddingModel      The model that produced the chunk embeddings, or null
     * @param embeddingDimensions The length of every chunk embedding, or null
     * @param chunks              The chunks of {@code content}: {@code start_offset} and {@code end_offset} (UTF-16 code units into
     *                            {@code content}), and optionally {@code modality}, {@code ocr}, {@code locators} and
     *                            {@code embeddings} keyed by model. Kept as parsed maps: the chunk schema is still a proposal
     * @param attachments         The files embedded in the document, as a flat list of results of this same shape; their
     *                            {@code metadata.path} gives the nesting
     * @param error               Why this document could not be extracted, or null. Lets one attachment fail without failing the
     *                            response
     * @param status              The service's own verdict on this document: {@code ok}, {@code partial} (extracted, with parts
     *                            missing) or {@code failed}; null if the service does not report one. Not a parser's status
     */
    public record Result(
        String content,
        String format,
        Map<String, Object> metadata,
        @Nullable String embeddingModel,
        @Nullable Integer embeddingDimensions,
        List<Map<String, Object>> chunks,
        List<Result> attachments,
        @Nullable String error,
        @Nullable String status
    ) implements InferenceResults, Writeable {

        public static final String CONTENT = "content";
        public static final String FORMAT = "format";
        public static final String METADATA = "metadata";
        public static final String EMBEDDING_MODEL = "embedding_model";
        public static final String EMBEDDING_DIMENSIONS = "embedding_dimensions";
        public static final String CHUNKS = "chunks";
        public static final String ATTACHMENTS = "attachments";
        public static final String ERROR = "error";
        public static final String STATUS = "status";

        private static final TransportVersion INFERENCE_API_DOCUMENT_EXTRACTION_CHUNKS = TransportVersion.fromName(
            "inference_api_document_extraction_chunks"
        );

        public static ConstructingObjectParser<Result, Void> createParser(boolean ignoreUnknownFields) {
            return createParser(ignoreUnknownFields, true);
        }

        /**
         * @param contentRequired false for attachments: one that failed has an {@code error} and no content
         */
        private static ConstructingObjectParser<Result, Void> createParser(boolean ignoreUnknownFields, boolean contentRequired) {
            @SuppressWarnings("unchecked")
            ConstructingObjectParser<Result, Void> parser = new ConstructingObjectParser<>(
                "document_extraction_result",
                ignoreUnknownFields,
                a -> new Result(
                    Objects.requireNonNullElse((String) a[0], ""),
                    (String) a[1],
                    (Map<String, Object>) a[2],
                    (String) a[3],
                    (Integer) a[4],
                    (List<Map<String, Object>>) a[5],
                    (List<Result>) a[6],
                    (String) a[7],
                    (String) a[8]
                )
            );
            parser.declareString(contentRequired ? constructorArg() : optionalConstructorArg(), new ParseField(CONTENT));
            parser.declareString(constructorArg(), new ParseField(FORMAT));
            parser.declareField(
                optionalConstructorArg(),
                (p, c) -> p.mapOrdered(),
                new ParseField(METADATA),
                ObjectParser.ValueType.OBJECT
            );
            parser.declareString(optionalConstructorArg(), new ParseField(EMBEDDING_MODEL));
            parser.declareInt(optionalConstructorArg(), new ParseField(EMBEDDING_DIMENSIONS));
            parser.declareObjectArray(optionalConstructorArg(), (p, c) -> p.mapOrdered(), new ParseField(CHUNKS));
            parser.declareObjectArray(
                optionalConstructorArg(),
                (p, c) -> createParser(ignoreUnknownFields, false).apply(p, c),
                new ParseField(ATTACHMENTS)
            );
            parser.declareString(optionalConstructorArg(), new ParseField(ERROR));
            parser.declareString(optionalConstructorArg(), new ParseField(STATUS));
            return parser;
        }

        public Result(String content, String format, @Nullable Map<String, Object> metadata) {
            this(content, format, metadata, null, null, null, null, null, null);
        }

        public Result(
            String content,
            String format,
            @Nullable Map<String, Object> metadata,
            @Nullable String embeddingModel,
            @Nullable Integer embeddingDimensions,
            @Nullable List<Map<String, Object>> chunks,
            @Nullable List<Result> attachments,
            @Nullable String error,
            @Nullable String status
        ) {
            this.content = Objects.requireNonNull(content);
            this.format = Objects.requireNonNull(format);
            this.metadata = Objects.requireNonNullElse(metadata, Map.of());
            this.embeddingModel = embeddingModel;
            this.embeddingDimensions = embeddingDimensions;
            this.chunks = Objects.requireNonNullElse(chunks, List.of());
            this.attachments = Objects.requireNonNullElse(attachments, List.of());
            this.error = error;
            this.status = status;
        }

        public Result(StreamInput in) throws IOException {
            this(in.readString(), in.readString(), in.readGenericMap(), in);
        }

        private Result(String content, String format, Map<String, Object> metadata, StreamInput in) throws IOException {
            this(
                content,
                format,
                metadata,
                hasChunks(in.getTransportVersion()) ? in.readOptionalString() : null,
                hasChunks(in.getTransportVersion()) ? in.readOptionalVInt() : null,
                hasChunks(in.getTransportVersion()) ? in.readCollectionAsList(StreamInput::readGenericMap) : null,
                hasChunks(in.getTransportVersion()) ? in.readCollectionAsList(Result::new) : null,
                hasChunks(in.getTransportVersion()) ? in.readOptionalString() : null,
                hasChunks(in.getTransportVersion()) ? in.readOptionalString() : null
            );
        }

        private static boolean hasChunks(TransportVersion version) {
            return version.supports(INFERENCE_API_DOCUMENT_EXTRACTION_CHUNKS);
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            out.writeString(content);
            out.writeString(format);
            out.writeGenericMap(metadata);
            if (hasChunks(out.getTransportVersion())) {
                out.writeOptionalString(embeddingModel);
                out.writeOptionalVInt(embeddingDimensions);
                out.writeCollection(chunks, StreamOutput::writeGenericMap);
                out.writeCollection(attachments);
                out.writeOptionalString(error);
                out.writeOptionalString(status);
            }
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            builder.startObject();
            builder.field(CONTENT, content);
            builder.field(FORMAT, format);
            if (metadata.isEmpty() == false) {
                builder.field(METADATA, metadata);
            }
            if (embeddingModel != null) {
                builder.field(EMBEDDING_MODEL, embeddingModel);
            }
            if (embeddingDimensions != null) {
                builder.field(EMBEDDING_DIMENSIONS, embeddingDimensions);
            }
            if (chunks.isEmpty() == false) {
                builder.field(CHUNKS, chunks);
            }
            if (attachments.isEmpty() == false) {
                builder.xContentList(ATTACHMENTS, attachments, params);
            }
            if (error != null) {
                builder.field(ERROR, error);
            }
            if (status != null) {
                builder.field(STATUS, status);
            }
            builder.endObject();

            return builder;
        }

        @Override
        public String getResultsField() {
            return CONTENT;
        }

        @Override
        public Map<String, Object> asMap() {
            return asMap(CONTENT);
        }

        @Override
        public Map<String, Object> asMap(String outputField) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put(outputField, content);
            map.put(FORMAT, format);
            if (metadata.isEmpty() == false) {
                map.put(METADATA, metadata);
            }
            if (embeddingModel != null) {
                map.put(EMBEDDING_MODEL, embeddingModel);
            }
            if (embeddingDimensions != null) {
                map.put(EMBEDDING_DIMENSIONS, embeddingDimensions);
            }
            if (chunks.isEmpty() == false) {
                map.put(CHUNKS, chunks);
            }
            if (attachments.isEmpty() == false) {
                map.put(ATTACHMENTS, attachments.stream().map(Result::asMap).collect(Collectors.toList()));
            }
            if (error != null) {
                map.put(ERROR, error);
            }
            if (status != null) {
                map.put(STATUS, status);
            }
            return map;
        }

        @Override
        public Object predictedValue() {
            return content;
        }

        @Override
        public String getWriteableName() {
            return NAME;
        }
    }
}
