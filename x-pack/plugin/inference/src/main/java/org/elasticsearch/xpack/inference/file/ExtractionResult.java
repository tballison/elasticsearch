/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.core.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Response of the extraction service, see CONTRACT.md of the prototype. Documents and warnings stay as parsed JSON maps
 * so the PoC tracks the contract without a class per element.
 *
 * @param status {@code ok}, {@code partial} or {@code failed}
 * @param embeddingDimensions length of every vector, or null when the service produced none
 * @param documents container (id_path "") plus embedded documents
 */
public record ExtractionResult(
    String status,
    @Nullable String error,
    @Nullable String embeddingModel,
    @Nullable Integer embeddingDimensions,
    @Nullable Long size,
    @Nullable String sha256,
    List<Map<String, Object>> documents,
    List<Map<String, Object>> warnings
) {

    public static ExtractionResult failed(String error) {
        return new ExtractionResult("failed", error, null, null, null, null, List.of(), List.of());
    }

    @SuppressWarnings("unchecked")
    public static ExtractionResult fromMap(Map<String, Object> m) {
        Object size = m.get("size");
        Object dims = m.get("embedding_dimensions");
        return new ExtractionResult(
            (String) m.getOrDefault("status", "ok"),
            m.get("error") == null ? null : m.get("error").toString(),
            (String) m.get("embedding_model"),
            dims instanceof Number d ? d.intValue() : null,
            size instanceof Number n ? n.longValue() : null,
            (String) m.get("sha256"),
            (List<Map<String, Object>>) m.getOrDefault("documents", List.of()),
            (List<Map<String, Object>>) m.getOrDefault("warnings", List.of())
        );
    }

    public boolean isFailed() {
        return "failed".equals(status) || documents.isEmpty();
    }
}
