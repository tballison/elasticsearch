/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import java.util.Locale;

/** How documents embedded in a file (attachments) are indexed. PoC. */
public enum AttachmentStrategy {
    SEPARATE,
    FLATTEN,
    SKIP;

    public static AttachmentStrategy fromString(String s) {
        try {
            return valueOf(s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("attachments must be one of [separate, flatten, skip], got [" + s + "]");
        }
    }

    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT);
    }
}
