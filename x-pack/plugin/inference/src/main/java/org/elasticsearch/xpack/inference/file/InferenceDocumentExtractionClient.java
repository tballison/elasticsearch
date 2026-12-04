/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.client.internal.Client;
import org.elasticsearch.common.settings.Setting;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.util.concurrent.AbstractRunnable;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.inference.DataFormat;
import org.elasticsearch.inference.DataType;
import org.elasticsearch.inference.DocumentExtractionRequest;
import org.elasticsearch.inference.InferenceString;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.xpack.core.inference.action.DocumentExtractionAction;
import org.elasticsearch.xpack.core.inference.action.InferenceAction;
import org.elasticsearch.xpack.core.inference.results.DocumentExtractionResults;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.elasticsearch.xpack.core.ClientHelper.INFERENCE_ORIGIN;
import static org.elasticsearch.xpack.core.ClientHelper.executeAsyncWithOrigin;
import static org.elasticsearch.xpack.inference.InferencePlugin.UTILITY_THREAD_POOL_NAME;

/**
 * {@link DocumentExtractionClient} that calls a {@code document_extraction} inference endpoint, {@link #INFERENCE_ID_SETTING}.
 * The file is sent as one input of type {@link DataType#FILE}; its name goes in the {@code parameters} task setting. Chunks,
 * embeddings and embedded files are read from the result's optional {@code chunks}, {@code embedding_model},
 * {@code embedding_dimensions} and {@code attachments} fields. PoC.
 */
public class InferenceDocumentExtractionClient implements DocumentExtractionClient {
    private static final Logger logger = LogManager.getLogger(InferenceDocumentExtractionClient.class);

    public static final Setting<String> INFERENCE_ID_SETTING = Setting.simpleString(
        "xpack.inference.file.extraction.inference_id",
        ".doc-ai",
        Setting.Property.NodeScope
    );

    // Extraction (parsing + OCR) can be silent for minutes; the task type's default is two minutes
    static final TimeValue REQUEST_TIMEOUT = TimeValue.timeValueMinutes(10);

    static final String BASE64_PREFIX = "data:application/octet-stream;base64,";
    static final String PARAMETERS = "parameters";
    static final String FILENAME = "filename";
    static final String PATH = "path";
    static final String PARSER_METADATA = "parser";
    private static final List<String> RESPONSE_LEVEL_METADATA = List.of(
        "status",
        "sha256",
        "size",
        "warnings",
        "skipped",
        "chunker",
        "took_ms"
    );

    private final String inferenceId;
    private final Client client;
    private final ThreadPool threadPool;

    public InferenceDocumentExtractionClient(Settings settings, Client client, ThreadPool threadPool) {
        this.inferenceId = INFERENCE_ID_SETTING.get(settings);
        this.client = Objects.requireNonNull(client);
        this.threadPool = Objects.requireNonNull(threadPool);
    }

    @Override
    public void extract(FileSource source, ActionListener<ExtractionResult> listener) {
        var once = ActionListener.notifyOnce(listener);
        // Building the data URI copies a large inline base64 source: too much work for a transport thread, so fork.
        // AbstractRunnable: rejection reaches onFailure, so the listener is completed on every path.
        threadPool.executor(UTILITY_THREAD_POOL_NAME).execute(new AbstractRunnable() {
            @Override
            protected void doRun() {
                executeAsyncWithOrigin(
                    client,
                    INFERENCE_ORIGIN,
                    DocumentExtractionAction.INSTANCE,
                    toRequest(inferenceId, source),
                    ActionListener.wrap(response -> once.onResponse(toExtractionResult(inferenceId, response)), e -> unavailable(once, e))
                );
            }

            @Override
            public void onFailure(Exception e) {
                unavailable(once, e);
            }
        });
    }

    static DocumentExtractionAction.Request toRequest(String inferenceId, FileSource source) {
        InferenceString input = source.data() != null
            ? new InferenceString(DataType.FILE, DataFormat.BASE64, BASE64_PREFIX + source.data())
            : new InferenceString(DataType.FILE, DataFormat.URL, source.uri());
        // mutable: services remove the task settings they recognize
        Map<String, Object> taskSettings = new HashMap<>();
        if (source.filename() != null) {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put(FILENAME, source.filename());
            taskSettings.put(PARAMETERS, parameters);
        }
        return new DocumentExtractionAction.Request(
            inferenceId,
            new DocumentExtractionRequest(List.of(input), taskSettings),
            REQUEST_TIMEOUT
        );
    }

    // Never throws
    static ExtractionResult toExtractionResult(String inferenceId, InferenceAction.Response response) {
        try {
            if (response.getResults() instanceof DocumentExtractionResults results && results.results().size() == 1) {
                return toExtractionResult(results.results().get(0));
            }
            return ExtractionResult.failed("extraction failed: unexpected response from inference endpoint [" + inferenceId + "]");
        } catch (Exception e) {
            return ExtractionResult.failed("extraction failed: unexpected response: " + e.getMessage());
        }
    }

    /**
     * The result is the container document; its {@code attachments} are the embedded documents, as a flat list whose
     * {@code metadata.path} gives the nesting. Document-level fields (name, title, ...) and, on the container, response-level ones
     * (warnings, sha256, size) are read from {@code metadata}.
     */
    @SuppressWarnings("unchecked")
    static ExtractionResult toExtractionResult(DocumentExtractionResults.Result result) {
        Map<String, Object> metadata = result.metadata();
        List<Map<String, Object>> documents = new ArrayList<>();
        documents.add(toDocument(result, ""));
        for (DocumentExtractionResults.Result attachment : result.attachments()) {
            documents.add(toDocument(attachment, attachment.metadata().get(PATH) instanceof String path ? path : null));
        }
        Object error = result.error() != null ? result.error() : metadata.get("error");
        Object size = metadata.get("size");
        return new ExtractionResult(
            result.status() != null ? result.status() : error == null ? "ok" : "failed",
            error == null ? null : error.toString(),
            result.embeddingModel(),
            result.embeddingDimensions(),
            size instanceof Number n ? n.longValue() : null,
            metadata.get("sha256") instanceof String sha256 ? sha256 : null,
            documents,
            metadata.get("warnings") instanceof List<?> warnings ? (List<Map<String, Object>>) warnings : List.of()
        );
    }

    private static Map<String, Object> toDocument(DocumentExtractionResults.Result result, String idPath) {
        Map<String, Object> document = new LinkedHashMap<>(result.metadata());
        RESPONSE_LEVEL_METADATA.forEach(document::remove);
        document.remove(PATH);
        Object parserMetadata = document.remove(PARSER_METADATA);
        document.put("id_path", idPath);
        document.put("metadata", parserMetadata instanceof Map<?, ?> ? parserMetadata : new LinkedHashMap<>());
        document.put("content", result.content());
        document.put("chunks", result.chunks());
        return document;
    }

    private static void unavailable(ActionListener<ExtractionResult> listener, Exception e) {
        logger.debug("document extraction request failed", e);
        listener.onResponse(ExtractionResult.failed("extraction unavailable: " + (e.getMessage() == null ? e.toString() : e.getMessage())));
    }
}
