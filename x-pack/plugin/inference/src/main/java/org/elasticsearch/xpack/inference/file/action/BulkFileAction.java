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
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Puts many files into one index ({@code POST /{index}/_file/_bulk}), one {@link PutFileAction} per item, serially. A bad item is a failed
 * item, not a failed request. Runs on the coordinating node only. PoC.
 */
public class BulkFileAction extends ActionType<BulkFileAction.Response> {

    public static final String NAME = "indices:data/write/file/bulk";
    public static final BulkFileAction INSTANCE = new BulkFileAction();

    private BulkFileAction() {
        super(NAME);
    }

    /**
     * One NDJSON pair. Exactly one of {@code request} (parsed) and {@code failure} (could not be parsed) is set.
     *
     * @param op the action name from the NDJSON action line, {@code put} or {@code post}
     */
    public record Item(String op, @Nullable PutFileAction.Request request, @Nullable PutFileAction.Response failure) {
        public Item {
            Objects.requireNonNull(op);
            if ((request == null) == (failure == null)) {
                throw new IllegalArgumentException("exactly one of request or failure is required");
            }
        }
    }

    /** The items of one {@code _bulk} call, all against {@code index}. */
    public static class Request extends UntypedActionRequest implements IndicesRequest {
        private final String index;
        private final List<Item> items;
        private boolean shouldStoreResult;

        public Request(String index, List<Item> items) {
            this.index = Objects.requireNonNull(index);
            this.items = Objects.requireNonNull(items);
        }

        public String index() {
            return index;
        }

        public List<Item> items() {
            return items;
        }

        @Override
        public String[] indices() {
            return new String[] { index };
        }

        @Override
        public IndicesOptions indicesOptions() {
            return IndicesOptions.strictSingleIndexNoExpandForbidClosed();
        }

        /** Set for {@code wait_for_completion=false}, so the response lands in the {@code .tasks} index for {@code GET _tasks/{id}}. */
        public void setShouldStoreResult(boolean shouldStoreResult) {
            this.shouldStoreResult = shouldStoreResult;
        }

        @Override
        public boolean getShouldStoreResult() {
            return shouldStoreResult;
        }

        @Override
        public ActionRequestValidationException validate() {
            return null;
        }

        @Override
        public String getDescription() {
            return "bulk file [" + index + "] items [" + items.size() + "]";
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }
    }

    /** Result of one item: the put response keyed by its op, plus {@code http_status}. */
    public record ItemResult(String op, PutFileAction.Response response) {}

    /** {@code {"errors": bool, "items": [{op: {...put response..., "http_status": n}}]}}, always HTTP 200. */
    public static class Response extends ActionResponse implements ToXContentObject {
        private final List<ItemResult> items;

        public Response(List<ItemResult> items) {
            this.items = items;
        }

        public List<ItemResult> items() {
            return items;
        }

        public boolean hasErrors() {
            return items.stream().anyMatch(i -> i.response().restStatus().getStatus() >= 300);
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            builder.startObject();
            builder.field("errors", hasErrors());
            builder.startArray("items");
            for (ItemResult item : items) {
                builder.startObject();
                builder.startObject(item.op());
                item.response().innerToXContent(builder, params);
                builder.field("http_status", item.response().restStatus().getStatus());
                builder.endObject();
                builder.endObject();
            }
            builder.endArray();
            return builder.endObject();
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }

        @Override
        public String toString() {
            return "BulkFileAction.Response[items=" + items.size() + ", errors=" + hasErrors() + "]";
        }
    }
}
