/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.action;

import org.elasticsearch.action.ActionRequestValidationException;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.action.IndicesRequest;
import org.elasticsearch.action.UntypedActionRequest;
import org.elasticsearch.action.support.IndicesOptions;
import org.elasticsearch.action.support.TransportAction;
import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lists the documents derived from a file id ({@code GET /{index}/_file/{id}}). Runs on the coordinating node only. PoC.
 */
public class GetFileAction extends ActionType<GetFileAction.Response> {

    public static final String NAME = "indices:data/read/file/get";
    public static final GetFileAction INSTANCE = new GetFileAction();

    private GetFileAction() {
        super(NAME);
    }

    /** Index and file id to look up. */
    public static class Request extends UntypedActionRequest implements IndicesRequest {
        private final String index;
        private final String id;

        public Request(String index, String id) {
            this.index = Objects.requireNonNull(index);
            this.id = Objects.requireNonNull(id);
        }

        public String index() {
            return index;
        }

        public String id() {
            return id;
        }

        @Override
        public String[] indices() {
            return new String[] { index };
        }

        @Override
        public IndicesOptions indicesOptions() {
            return IndicesOptions.strictSingleIndexNoExpandForbidClosed();
        }

        @Override
        public ActionRequestValidationException validate() {
            return null;
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }
    }

    /**
     * {@code {"_id", "found": false}} when nothing matched, else the aggregated status, the container's {@code file} object, the documents
     * and all their warnings.
     */
    public static class Response extends ActionResponse implements ToXContentObject {
        private final String id;
        private final boolean found;
        @Nullable
        private final String status;
        @Nullable
        private final Map<String, Object> file;
        private final List<PutFileAction.Document> documents;
        private final List<String> warnings;

        public static Response notFound(String id) {
            return new Response(id, false, null, null, List.of(), List.of());
        }

        public Response(
            String id,
            boolean found,
            @Nullable String status,
            @Nullable Map<String, Object> file,
            List<PutFileAction.Document> documents,
            List<String> warnings
        ) {
            this.id = id;
            this.found = found;
            this.status = status;
            this.file = file;
            this.documents = documents;
            this.warnings = warnings;
        }

        public boolean found() {
            return found;
        }

        public RestStatus restStatus() {
            return found ? RestStatus.OK : RestStatus.NOT_FOUND;
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            builder.startObject();
            builder.field("_id", id);
            builder.field("found", found);
            if (found) {
                builder.field("status", status);
                builder.field("file", file);
                builder.startArray("documents");
                for (PutFileAction.Document d : documents) {
                    d.toXContent(builder, params);
                }
                builder.endArray();
                builder.stringListField("warnings", warnings);
            }
            return builder.endObject();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }
    }
}
