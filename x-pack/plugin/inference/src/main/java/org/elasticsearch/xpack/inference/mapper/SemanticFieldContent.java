/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.mapper;

import org.apache.lucene.index.LeafReaderContext;
import org.elasticsearch.index.mapper.MappedFieldType;
import org.elasticsearch.index.mapper.ValueFetcher;
import org.elasticsearch.index.query.SearchExecutionContext;
import org.elasticsearch.inference.InferenceString;
import org.elasticsearch.search.lookup.Source;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.elasticsearch.xpack.inference.mapper.OffsetSourceFieldMapper.OffsetSource;

public class SemanticFieldContent {
    private final List<String> textValues;
    private final Map<Integer, Map<?, ?>> mapValues;

    public SemanticFieldContent(Object fieldValue) {
        if (fieldValue == null) {
            this.textValues = List.of();
            this.mapValues = Map.of();
        } else if (fieldValue instanceof List<?> list) {
            this.textValues = new ArrayList<>(list.size());
            this.mapValues = new HashMap<>(list.size());
            parseFieldValues(list, textValues, mapValues);
        } else {
            this.textValues = new ArrayList<>(1);
            this.mapValues = new HashMap<>(1);
            parseFieldValues(List.of(fieldValue), textValues, mapValues);
        }
    }

    /**
     * Loads the values that chunk offsets for {@code fieldType} are relative to: only those assigned directly to the field,
     * excluding values copied in through {@code copy_to}.
     */
    public static SemanticFieldContent load(
        MappedFieldType fieldType,
        SearchExecutionContext context,
        LeafReaderContext readerContext,
        Source source,
        int docId
    ) throws IOException {
        ValueFetcher fetcher;
        if (fieldType instanceof SemanticFieldMapper.SemanticFieldType semanticFieldType) {
            fetcher = semanticFieldType.directValueFetcher(context);
        } else {
            fetcher = new OriginalValuesSemanticFieldValueFetcher(
                Set.of(fieldType.name()),
                context.getIndexSettings().getIgnoredSourceFormat()
            );
        }
        fetcher.setNextReader(readerContext);
        return new SemanticFieldContent(fetcher.fetchValues(source, docId, new ArrayList<>()));
    }

    /**
     * Resolves the content referenced by the given {@link OffsetSource}.
     * Returns a {@link Map} for object inputs (representing an {@link InferenceString}) or a {@link String} for text chunk inputs.
     *
     * @param offset The offset to use the resolve the content
     * @return The resolved content
     * @throws IllegalArgumentException If the offset refers to an object input, but the referenced object is missing
     * @throws IndexOutOfBoundsException If the offset refers to a text input, but the start or end offset is out of bounds
     */
    public Object resolve(OffsetSource offset) {
        if (offset.inputIndex() != null) {
            Map<?, ?> mapValue = getMapValue(offset.inputIndex());
            if (mapValue == null) {
                throw new IllegalArgumentException("Missing object value at input index [" + offset.inputIndex() + "]");
            }
            return mapValue;
        }

        return getChunkText(offset.start(), offset.end());
    }

    /**
     * Resolves a {@code (startOffset, endOffset)} pair back to the original substring of one of the underlying text values.
     * <p>
     * Offsets are expressed against a <em>virtual concatenation</em> of all string inputs, with a single separator character inserted
     * between adjacent values. This matches the representation produced by
     * {@code ShardBulkInferenceActionFilter#addInferenceRequestsForSourceFieldValues}, which accumulates an {@code offsetAdjustment} of
     * {@code string.length() + 1} per value so that every text chunk offset is global within that virtual string.
     * <p>
     * Because inference never produces chunks that straddle two source values, this method rejects spans that cross a value boundary
     * or whose start falls on a separator position.
     *
     * @param startOffset the start offset (inclusive) of the chunk within the virtual concatenated string
     * @param endOffset   the end offset (exclusive) of the chunk within the virtual concatenated string
     * @return the substring of the source text value identified by the offsets
     * @throws IndexOutOfBoundsException if the start or end offset is invalid
     */
    String getChunkText(int startOffset, int endOffset) {
        int[] located = locate(startOffset, endOffset);
        return textValues.get(located[0]).substring(located[1], located[2]);
    }

    /**
     * Checks chunks supplied by the caller in {@code _inference_fields} against the values in the same document, so that offsets
     * that cannot be resolved are rejected when the document is indexed rather than when it is searched.
     *
     * @param inferenceFieldValue the field's entry under {@code _inference_fields}
     * @param sourceValues returns the document's value for a source field name, or {@code null} if the document has none
     * @param partialDocument {@code true} for a partial update: a source field missing from the document cannot be checked
     * @return a description of the first invalid chunk, or {@code null} if there is none
     */
    public static String validateSuppliedChunks(
        Object inferenceFieldValue,
        Function<String, Object> sourceValues,
        boolean partialDocument
    ) {
        if (inferenceFieldValue instanceof Map<?, ?> fieldMap
            && fieldMap.get(SemanticTextField.INFERENCE_FIELD) instanceof Map<?, ?> inference
            && inference.get(SemanticTextField.CHUNKS_FIELD) instanceof Map<?, ?> chunksBySourceField) {
            for (var entry : chunksBySourceField.entrySet()) {
                if (entry.getValue() instanceof List<?> chunks && chunks.isEmpty() == false) {
                    String sourceField = String.valueOf(entry.getKey());
                    Object value = sourceValues.apply(sourceField);
                    if (value == null && partialDocument) {
                        continue;
                    }
                    String error = new SemanticFieldContent(value).validateChunks(sourceField, chunks);
                    if (error != null) {
                        return error;
                    }
                }
            }
        }
        return null;
    }

    private String validateChunks(String sourceField, List<?> chunks) {
        for (Object chunkObj : chunks) {
            if (chunkObj instanceof Map<?, ?> chunk) {
                if (chunk.get(SemanticTextField.CHUNKED_INPUT_INDEX_FIELD) instanceof Number inputIndex) {
                    if (getMapValue(inputIndex.intValue()) == null) {
                        return "no object value at input index [" + inputIndex + "] of [" + sourceField + "]";
                    }
                } else if (chunk.get(SemanticTextField.CHUNKED_START_OFFSET_FIELD) instanceof Number start
                    && chunk.get(SemanticTextField.CHUNKED_END_OFFSET_FIELD) instanceof Number end) {
                        try {
                            locate(start.intValue(), end.intValue());
                        } catch (IndexOutOfBoundsException e) {
                            return e.getMessage() + " for the value of [" + sourceField + "]";
                        }
                    }
            }
        }
        return null;
    }

    /**
     * @return the index of the text value the offsets fall in, and the start and end offsets within that value
     */
    private int[] locate(int startOffset, int endOffset) {
        if (textValues.isEmpty()) {
            throw new IndexOutOfBoundsException("Chunk text offset [" + startOffset + ", " + endOffset + "] is out of bounds");
        }

        // Find the text value that corresponds with the offest
        int textValueIndex = 0;
        int currentStartOffset = startOffset;
        int currentEndOffset = endOffset;
        String currentTextValue = textValues.get(textValueIndex);
        while (currentStartOffset >= currentTextValue.length()) {
            if (++textValueIndex >= textValues.size()) {
                throw new IndexOutOfBoundsException("Chunk text offset [" + startOffset + ", " + endOffset + "] is out of bounds");
            }

            // Add one to account for separator character between text values
            int offsetAdjustment = currentTextValue.length() + 1;
            currentStartOffset -= offsetAdjustment;
            currentEndOffset -= offsetAdjustment;
            if (currentStartOffset < 0) {
                throw new IndexOutOfBoundsException("Start offset [" + startOffset + "] refers to a separator character");
            }

            currentTextValue = textValues.get(textValueIndex);
        }

        if (currentEndOffset > currentTextValue.length()) {
            throw new IndexOutOfBoundsException("End offset [" + endOffset + "] crosses a text value boundary");
        }

        if (currentEndOffset < currentStartOffset) {
            throw new IndexOutOfBoundsException("End offset [" + endOffset + "] is before start offset [" + startOffset + "]");
        }

        return new int[] { textValueIndex, currentStartOffset, currentEndOffset };
    }

    Map<?, ?> getMapValue(int inputIndex) {
        var mapValue = mapValues.get(inputIndex);
        if (mapValue == null) {
            return null;
        } else {
            return Collections.unmodifiableMap(mapValue);
        }
    }

    private static void parseFieldValues(List<?> fieldValues, List<String> textValues, Map<Integer, Map<?, ?>> mapValues) {
        int valueIndex = 0;
        for (Object value : fieldValues) {
            if (value instanceof Map<?, ?> map) {
                mapValues.put(valueIndex, map);
            } else {
                textValues.add(value.toString());
            }

            valueIndex++;
        }
    }
}
