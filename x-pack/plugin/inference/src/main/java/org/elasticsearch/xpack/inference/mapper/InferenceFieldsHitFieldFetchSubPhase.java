/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.mapper;

import org.apache.lucene.index.LeafReaderContext;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.document.DocumentField;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.index.mapper.InferenceMetadataFieldsMapper;
import org.elasticsearch.search.fetch.FetchContext;
import org.elasticsearch.search.fetch.FetchSubPhase;
import org.elasticsearch.search.fetch.FetchSubPhaseProcessor;
import org.elasticsearch.search.fetch.StoredFieldsSpec;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.XContentType;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Makes an {@code _inference_fields} value that is still a field of the hit safe to send to another node.
 * <p>
 * The value is fetched as {@link SemanticTextField} objects. When vectors are requested in {@code _source}, the fetch source phase
 * moves the value into {@code _source} and nothing is left on the hit. In the other cases (source disabled, or a nested inner hit)
 * the value stays a hit field, and a hit's fields cross the wire as generic values, which a {@link SemanticTextField} is not. This
 * phase runs after the fetch source phase and converts only what is left, so the common path does no extra work.
 * </p>
 */
public class InferenceFieldsHitFieldFetchSubPhase implements FetchSubPhase {

    @Override
    public FetchSubPhaseProcessor getProcessor(FetchContext fetchContext) {
        var mappingLookup = fetchContext.getSearchExecutionContext().getMappingLookup();
        if (fetchContext.fetchFieldsContext() == null
            || mappingLookup.inferenceFields().isEmpty()
            || InferenceMetadataFieldsMapper.isEnabled(mappingLookup) == false) {
            return null;
        }
        return new FetchSubPhaseProcessor() {
            @Override
            public void setNextReader(LeafReaderContext readerContext) {}

            @Override
            public void process(FetchSubPhase.HitContext hitContext) throws IOException {
                DocumentField field = hitContext.hit().removeDocumentField(InferenceMetadataFieldsMapper.NAME);
                if (field == null) {
                    return;
                }
                List<Object> values = new ArrayList<>(field.getValues().size());
                for (Object value : field.getValues()) {
                    values.add(value instanceof Map<?, ?> map ? toPlainMap(map) : value);
                }
                hitContext.hit().setDocumentField(new DocumentField(field.getName(), values));
            }

            @Override
            public StoredFieldsSpec storedFieldsSpec() {
                return StoredFieldsSpec.NO_REQUIREMENTS;
            }
        };
    }

    private static Map<String, Object> toPlainMap(Map<?, ?> byField) throws IOException {
        Map<String, Object> result = new HashMap<>();
        for (var entry : byField.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof ToXContent toXContent) {
                BytesReference bytes = XContentHelper.toXContent(toXContent, XContentType.JSON, false);
                value = XContentHelper.convertToMap(bytes, true, XContentType.JSON).v2();
            }
            result.put(String.valueOf(entry.getKey()), value);
        }
        return result;
    }
}
