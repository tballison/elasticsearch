/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.core.Nullable;

import java.util.Map;

/** Where the bytes of a file come from: inline base64 {@code data} or a {@code uri}. Exactly one is set. PoC. */
public record FileSource(@Nullable String data, @Nullable String uri, @Nullable String filename) {

    public FileSource {
        if ((data == null) == (uri == null)) {
            throw new IllegalArgumentException("source requires exactly one of [data] or [uri]");
        }
    }

    @SuppressWarnings("unchecked")
    public static FileSource fromMap(Object o) {
        if (o instanceof Map<?, ?> == false) {
            throw new IllegalArgumentException("[source] with [data] or [uri] is required");
        }
        Map<String, Object> m = (Map<String, Object>) o;
        return new FileSource((String) m.get("data"), (String) m.get("uri"), (String) m.get("filename"));
    }
}
