/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file;

import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionRequest;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.action.support.PlainActionFuture;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.inference.DataFormat;
import org.elasticsearch.inference.DataType;
import org.elasticsearch.inference.InferenceString;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.test.client.NoOpClient;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.xpack.core.inference.action.DocumentExtractionAction;
import org.elasticsearch.xpack.core.inference.action.InferenceAction;
import org.elasticsearch.xpack.core.inference.results.DocumentExtractionResults;
import org.junit.After;
import org.junit.Before;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.elasticsearch.xpack.inference.Utils.inferenceUtilityExecutors;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

public class InferenceDocumentExtractionClientTests extends ESTestCase {

    private ThreadPool threadPool;

    @Before
    public void init() {
        threadPool = createThreadPool(inferenceUtilityExecutors());
    }

    @After
    public void shutdown() {
        terminate(threadPool);
    }

    public void testExtract_Ok() {
        var seen = new AtomicReference<DocumentExtractionAction.Request>();
        List<Map<String, Object>> chunks = List.of(
            Map.of("start_offset", 0, "end_offset", 5, "embeddings", Map.of("dummy-8", List.of(1.0)))
        );
        var attachment = new DocumentExtractionResults.Result(
            "inner",
            "markdown",
            Map.of("path", "/1", "name", "inner.txt", "resource_type", "attachment", "depth", 1),
            null,
            null,
            chunks,
            null,
            null,
            null
        );
        var container = new DocumentExtractionResults.Result(
            "hello",
            "markdown",
            Map.of("path", "", "title", "A title", "parser", Map.of("dc:title", "A title"), "sha256", "abc", "size", 5),
            "dummy-8",
            1,
            chunks,
            List.of(attachment),
            null,
            "partial"
        );

        var result = extract(clientAnswering(seen, container, null), new FileSource("aGVsbG8=", null, "x.docx"));

        // the service's typed status, not anything in metadata
        assertThat(result.status(), is("partial"));
        assertThat(result.isFailed(), is(false));
        assertThat(result.sha256(), is("abc"));
        assertThat(result.size(), is(5L));
        assertThat(result.embeddingModel(), is("dummy-8"));
        assertThat(result.embeddingDimensions(), is(1));
        assertThat(
            result.documents(),
            equalTo(
                List.of(
                    Map.of(
                        "id_path",
                        "",
                        "title",
                        "A title",
                        "metadata",
                        Map.of("dc:title", "A title"),
                        "content",
                        "hello",
                        "chunks",
                        chunks
                    ),
                    Map.of(
                        "id_path",
                        "/1",
                        "name",
                        "inner.txt",
                        "resource_type",
                        "attachment",
                        "depth",
                        1,
                        "metadata",
                        Map.of(),
                        "content",
                        "inner",
                        "chunks",
                        chunks
                    )
                )
            )
        );

        assertThat(seen.get().getInferenceEntityId(), is(".doc-ai"));
        assertThat(seen.get().getTimeout(), is(InferenceDocumentExtractionClient.REQUEST_TIMEOUT));
        var request = seen.get().getDocumentExtractionRequest();
        // not a PDF: the type is the generic one and the service detects the format
        assertThat(
            request.inputs(),
            equalTo(List.of(new InferenceString(DataType.FILE, DataFormat.BASE64, "data:application/octet-stream;base64,aGVsbG8=")))
        );
        assertThat(request.taskSettings(), equalTo(Map.of("parameters", Map.of("filename", "x.docx"))));
    }

    public void testExtract_ByUri() {
        var seen = new AtomicReference<DocumentExtractionAction.Request>();
        extract(
            clientAnswering(seen, new DocumentExtractionResults.Result("", "markdown", null), null),
            new FileSource(null, "http://example.com/x.pdf", null)
        );

        var request = seen.get().getDocumentExtractionRequest();
        assertThat(request.inputs(), equalTo(List.of(new InferenceString(DataType.FILE, DataFormat.URL, "http://example.com/x.pdf"))));
        assertThat(request.taskSettings(), equalTo(Map.of()));
    }

    public void testExtract_FailedExtractionKeepsServiceError() {
        var failed = new DocumentExtractionResults.Result(
            "",
            "markdown",
            Map.of(),
            null,
            null,
            null,
            null,
            "encrypted",
            randomBoolean() ? "failed" : null
        );

        var result = extract(clientAnswering(new AtomicReference<>(), failed, null), new FileSource("aGVsbG8=", null, null));

        assertThat(result.isFailed(), is(true));
        assertThat(result.error(), is("encrypted"));
    }

    /** An endpoint that returns text only (the three common fields) gives one document without chunks. */
    public void testExtract_TextOnlyEndpoint() {
        var result = extract(
            clientAnswering(new AtomicReference<>(), new DocumentExtractionResults.Result("some text", "markdown", null), null),
            new FileSource("aGVsbG8=", null, null)
        );

        assertThat(result.isFailed(), is(false));
        assertThat(result.embeddingModel(), is((String) null));
        assertThat(result.documents(), hasSize(1));
        assertThat(result.documents().get(0).get("content"), is("some text"));
        assertThat(result.documents().get(0).get("chunks"), is(List.of()));
    }

    public void testExtract_InferenceFailureReturnsUnavailable() {
        var result = extract(
            clientAnswering(
                new AtomicReference<>(),
                null,
                new ElasticsearchStatusException("Inference endpoint not found [.doc-ai]", RestStatus.NOT_FOUND)
            ),
            new FileSource("aGVsbG8=", null, null)
        );

        assertThat(result.isFailed(), is(true));
        assertThat(result.error(), startsWith("extraction unavailable: Inference endpoint not found"));
    }

    /**
     * A client standing in for the node client: the inference action behind it needs a registered endpoint and a remote service,
     * which a unit test does not have. It records the request and answers with the given result or failure.
     */
    private InferenceDocumentExtractionClient clientAnswering(
        AtomicReference<DocumentExtractionAction.Request> seen,
        DocumentExtractionResults.Result result,
        Exception failure
    ) {
        var client = new NoOpClient(threadPool) {
            @Override
            @SuppressWarnings("unchecked")
            protected <Request extends ActionRequest, Response extends ActionResponse> void doExecute(
                ActionType<Response> action,
                Request request,
                ActionListener<Response> listener
            ) {
                assertThat(action, is(DocumentExtractionAction.INSTANCE));
                seen.set((DocumentExtractionAction.Request) request);
                if (failure != null) {
                    listener.onFailure(failure);
                } else {
                    listener.onResponse((Response) new InferenceAction.Response(new DocumentExtractionResults(List.of(result))));
                }
            }
        };
        return new InferenceDocumentExtractionClient(Settings.EMPTY, client, threadPool);
    }

    private static ExtractionResult extract(InferenceDocumentExtractionClient client, FileSource source) {
        var future = new PlainActionFuture<ExtractionResult>();
        client.extract(source, future);
        return future.actionGet(TEST_REQUEST_TIMEOUT);
    }
}
