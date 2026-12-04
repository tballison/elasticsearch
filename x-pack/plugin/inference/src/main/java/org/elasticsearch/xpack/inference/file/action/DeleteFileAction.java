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
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.Objects;

/**
 * Deletes every document derived from a file id ({@code DELETE /{index}/_file/{id}}). Runs on the coordinating node only. PoC.
 */
public class DeleteFileAction extends ActionType<DeleteFileAction.Response> {

    public static final String NAME = "indices:data/write/file/delete";
    public static final DeleteFileAction INSTANCE = new DeleteFileAction();

    private DeleteFileAction() {
        super(NAME);
    }

    /** Index and file id to delete. */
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

    /** {@code {"_id", "deleted": n}}; 404 when nothing was deleted. */
    public static class Response extends ActionResponse implements ToXContentObject {
        private final String id;
        private final long deleted;

        public Response(String id, long deleted) {
            this.id = id;
            this.deleted = deleted;
        }

        public long deleted() {
            return deleted;
        }

        public RestStatus restStatus() {
            return deleted > 0 ? RestStatus.OK : RestStatus.NOT_FOUND;
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            return builder.startObject().field("_id", id).field("deleted", deleted).endObject();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }
    }
}
