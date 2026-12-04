/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.action.ActionListener;

/** Sends a file to the document extraction service. Never throws; failures arrive as {@link ExtractionResult#failed}. PoC. */
public interface DocumentExtractionClient {
    void extract(FileSource source, ActionListener<ExtractionResult> listener);
}
