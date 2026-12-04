/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.mapper;

import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.xcontent.ConstructingObjectParser;
import org.elasticsearch.xcontent.ObjectParser;
import org.elasticsearch.xcontent.ParseField;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;
import org.elasticsearch.xcontent.XContentFactory;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xcontent.XContentParserConfiguration;
import org.elasticsearch.xcontent.XContentType;

import java.io.IOException;
import java.util.List;

import static org.elasticsearch.xcontent.ConstructingObjectParser.constructorArg;
import static org.elasticsearch.xcontent.ConstructingObjectParser.optionalConstructorArg;

/**
 * Where a chunk came from inside the original file, for chunks produced by a document parser. Mirrors Apache Tika's
 * {@code org.apache.tika.inference.locator.Locators} and its JSON form ({@code ChunkSerializer}), except that Tika's {@code text}
 * locator is not accepted: a chunk's {@code start_offset}/{@code end_offset} already is its text locator.
 * <p>
 * Unknown locator types, and unknown keys inside a locator, are rejected rather than silently dropped.
 * </p>
 */
public record ChunkLocators(
    @Nullable List<Paginated> paginated,
    @Nullable List<Spatial> spatial,
    @Nullable List<Temporal> temporal,
    @Nullable List<Embedded> embedded
) implements ToXContentObject {

    static final String TEXT_FIELD = "text";
    static final String PAGINATED_FIELD = "paginated";
    static final String SPATIAL_FIELD = "spatial";
    static final String TEMPORAL_FIELD = "temporal";
    static final String EMBEDDED_FIELD = "embedded";
    static final String PAGE_FIELD = "page";
    static final String BBOX_FIELD = "bbox";
    static final String LABEL_FIELD = "label";
    static final String START_MS_FIELD = "start_ms";
    static final String END_MS_FIELD = "end_ms";
    static final String ID_PATH_FIELD = "id_path";
    static final String NAME_FIELD = "name";

    /** A 1-based page number with an optional normalized bounding box {@code [x0, y0, x1, y1]}. */
    public record Paginated(int page, @Nullable List<Float> bbox) {}

    /** A region of an image with an optional label. */
    public record Spatial(@Nullable List<Float> bbox, @Nullable String label) {}

    /** A time range in an audio or video stream. */
    public record Temporal(long startMs, long endMs) {}

    /** An embedded document (attachment), by Tika's embedded id path and optional resource name. */
    public record Embedded(String idPath, @Nullable String name) {}

    @SuppressWarnings("unchecked")
    private static final ConstructingObjectParser<Paginated, Void> PAGINATED_PARSER = new ConstructingObjectParser<>(
        PAGINATED_FIELD,
        false,
        args -> new Paginated((Integer) args[0], (List<Float>) args[1])
    );

    @SuppressWarnings("unchecked")
    private static final ConstructingObjectParser<Spatial, Void> SPATIAL_PARSER = new ConstructingObjectParser<>(
        SPATIAL_FIELD,
        false,
        args -> new Spatial((List<Float>) args[0], (String) args[1])
    );

    private static final ConstructingObjectParser<Temporal, Void> TEMPORAL_PARSER = new ConstructingObjectParser<>(
        TEMPORAL_FIELD,
        false,
        args -> new Temporal((Long) args[0], (Long) args[1])
    );

    private static final ConstructingObjectParser<Embedded, Void> EMBEDDED_PARSER = new ConstructingObjectParser<>(
        EMBEDDED_FIELD,
        false,
        args -> new Embedded((String) args[0], (String) args[1])
    );

    @SuppressWarnings("unchecked")
    private static final ConstructingObjectParser<ChunkLocators, Void> PARSER = new ConstructingObjectParser<>(
        SemanticTextField.CHUNKED_LOCATORS_FIELD,
        false,
        args -> {
            if (args[4] != null) {
                throw new IllegalArgumentException(
                    "["
                        + SemanticTextField.CHUNKED_LOCATORS_FIELD
                        + "."
                        + TEXT_FIELD
                        + "] is not supported; the chunk's ["
                        + SemanticTextField.CHUNKED_START_OFFSET_FIELD
                        + "] and ["
                        + SemanticTextField.CHUNKED_END_OFFSET_FIELD
                        + "] are its text locator"
                );
            }
            return new ChunkLocators(
                emptyToNull((List<Paginated>) args[0]),
                emptyToNull((List<Spatial>) args[1]),
                emptyToNull((List<Temporal>) args[2]),
                emptyToNull((List<Embedded>) args[3])
            );
        }
    );

    static {
        PAGINATED_PARSER.declareInt(constructorArg(), new ParseField(PAGE_FIELD));
        PAGINATED_PARSER.declareFloatArray(optionalConstructorArg(), new ParseField(BBOX_FIELD));

        SPATIAL_PARSER.declareFloatArray(optionalConstructorArg(), new ParseField(BBOX_FIELD));
        SPATIAL_PARSER.declareString(optionalConstructorArg(), new ParseField(LABEL_FIELD));

        TEMPORAL_PARSER.declareLong(constructorArg(), new ParseField(START_MS_FIELD));
        TEMPORAL_PARSER.declareLong(constructorArg(), new ParseField(END_MS_FIELD));

        EMBEDDED_PARSER.declareString(constructorArg(), new ParseField(ID_PATH_FIELD));
        EMBEDDED_PARSER.declareString(optionalConstructorArg(), new ParseField(NAME_FIELD));

        PARSER.declareObjectArray(optionalConstructorArg(), PAGINATED_PARSER, new ParseField(PAGINATED_FIELD));
        PARSER.declareObjectArray(optionalConstructorArg(), SPATIAL_PARSER, new ParseField(SPATIAL_FIELD));
        PARSER.declareObjectArray(optionalConstructorArg(), TEMPORAL_PARSER, new ParseField(TEMPORAL_FIELD));
        PARSER.declareObjectArray(optionalConstructorArg(), EMBEDDED_PARSER, new ParseField(EMBEDDED_FIELD));
        // Declared only so that it can be rejected with a specific message
        PARSER.declareField(optionalConstructorArg(), (p, c) -> {
            p.skipChildren();
            return Boolean.TRUE;
        }, new ParseField(TEXT_FIELD), ObjectParser.ValueType.VALUE_OBJECT_ARRAY);
    }

    /** Parses a {@code locators} object; returns {@code null} when it holds no locators, so that it round-trips as absent. */
    @Nullable
    static ChunkLocators parse(XContentParser parser) throws IOException {
        ChunkLocators locators = PARSER.parse(parser, null);
        return locators.isEmpty() ? null : locators;
    }

    /** Parses the serialized form written by {@link #toBytes}. */
    static ChunkLocators fromBytes(BytesReference bytes) throws IOException {
        try (
            XContentParser parser = XContentHelper.createParserNotCompressed(XContentParserConfiguration.EMPTY, bytes, XContentType.JSON)
        ) {
            parser.nextToken();
            return PARSER.parse(parser, null);
        }
    }

    BytesReference toBytes() throws IOException {
        try (XContentBuilder builder = XContentFactory.jsonBuilder()) {
            return BytesReference.bytes(toXContent(builder, EMPTY_PARAMS));
        }
    }

    boolean isEmpty() {
        return paginated == null && spatial == null && temporal == null && embedded == null;
    }

    @Override
    public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
        builder.startObject();
        if (paginated != null) {
            builder.startArray(PAGINATED_FIELD);
            for (Paginated p : paginated) {
                builder.startObject().field(PAGE_FIELD, p.page());
                if (p.bbox() != null) {
                    builder.field(BBOX_FIELD, p.bbox());
                }
                builder.endObject();
            }
            builder.endArray();
        }
        if (spatial != null) {
            builder.startArray(SPATIAL_FIELD);
            for (Spatial s : spatial) {
                builder.startObject();
                if (s.bbox() != null) {
                    builder.field(BBOX_FIELD, s.bbox());
                }
                if (s.label() != null) {
                    builder.field(LABEL_FIELD, s.label());
                }
                builder.endObject();
            }
            builder.endArray();
        }
        if (temporal != null) {
            builder.startArray(TEMPORAL_FIELD);
            for (Temporal t : temporal) {
                builder.startObject().field(START_MS_FIELD, t.startMs()).field(END_MS_FIELD, t.endMs()).endObject();
            }
            builder.endArray();
        }
        if (embedded != null) {
            builder.startArray(EMBEDDED_FIELD);
            for (Embedded e : embedded) {
                builder.startObject().field(ID_PATH_FIELD, e.idPath());
                if (e.name() != null) {
                    builder.field(NAME_FIELD, e.name());
                }
                builder.endObject();
            }
            builder.endArray();
        }
        return builder.endObject();
    }

    private static <T> List<T> emptyToNull(@Nullable List<T> list) {
        return list == null || list.isEmpty() ? null : list;
    }
}
