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
import org.elasticsearch.xpack.inference.file.AttachmentStrategy;
import org.elasticsearch.xpack.inference.file.FileSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Extracts a file and indexes the resulting documents under a file id ({@code PUT /{index}/_file/{id}}). Runs on the coordinating node
 * only, so neither the request nor the response is serialized. PoC.
 */
public class PutFileAction extends ActionType<PutFileAction.Response> {

    public static final String NAME = "indices:data/write/file/put";
    public static final PutFileAction INSTANCE = new PutFileAction();

    private PutFileAction() {
        super(NAME);
    }

    /**
     * Parses a {@code _file} body ({@code {"source": {...}, "fields": {...}}}).
     *
     * @throws IllegalArgumentException if the body has no valid {@code source}
     */
    @SuppressWarnings("unchecked")
    public static Request parseRequest(
        String index,
        @Nullable String id,
        @Nullable Map<String, Object> body,
        @Nullable AttachmentStrategy attachments
    ) {
        if (body == null) {
            throw new IllegalArgumentException("body.source with data or uri is required");
        }
        Object source = body.get("source");
        if (source instanceof Map<?, ?> m && (m.containsKey("data") || m.containsKey("uri"))) {
            Object fields = body.get("fields");
            if (fields != null && fields instanceof Map<?, ?> == false) {
                throw new IllegalArgumentException("[fields] must be an object");
            }
            final FileSource fileSource;
            try {
                fileSource = FileSource.fromMap(source);
            } catch (ClassCastException e) {
                throw new IllegalArgumentException("[source.data], [source.uri] and [source.filename] must be strings", e);
            }
            return new Request(index, id, fileSource, fields == null ? Map.of() : (Map<String, Object>) fields, attachments);
        }
        throw new IllegalArgumentException("body.source with data or uri is required");
    }

    /** A file to extract and index. {@code id} is null when the caller wants one generated. */
    public static class Request extends UntypedActionRequest implements IndicesRequest {
        private final String index;
        @Nullable
        private final String id;
        private final FileSource source;
        private final Map<String, Object> fields;
        @Nullable
        private final AttachmentStrategy attachments;
        private boolean shouldStoreResult;

        public Request(
            String index,
            @Nullable String id,
            FileSource source,
            Map<String, Object> fields,
            @Nullable AttachmentStrategy attachments
        ) {
            this.index = Objects.requireNonNull(index);
            this.id = id;
            this.source = Objects.requireNonNull(source);
            this.fields = Objects.requireNonNull(fields);
            this.attachments = attachments;
        }

        public String index() {
            return index;
        }

        @Nullable
        public String id() {
            return id;
        }

        public FileSource source() {
            return source;
        }

        public Map<String, Object> fields() {
            return fields;
        }

        @Nullable
        public AttachmentStrategy attachments() {
            return attachments;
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
            String name = source.filename() != null ? source.filename() : source.uri();
            return "put file [" + index + "][" + (id == null ? "" : id) + "]" + (name == null ? "" : " [" + name + "]");
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }
    }

    /** Overall outcome of a put. */
    public enum Status {
        OK,
        PARTIAL,
        FAILED;

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One indexed document derived from the file.
     *
     * @param type {@code container} or {@code attachment}
     * @param path embedded path, {@code ""} for the container
     */
    public record Document(String id, String type, @Nullable String path) implements ToXContentObject {
        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            return builder.startObject().field("_id", id).field("type", type).field("path", path).endObject();
        }
    }

    /**
     * Result of a put; mutable so the orchestration can fill it in as it goes. {@link #restStatus()} is the HTTP status of the REST
     * response (and {@code http_status} of a bulk item); it is not part of the body.
     */
    public static class Response extends ActionResponse implements ToXContentObject {
        @Nullable
        private final String id;
        private Status status = Status.FAILED;
        private final List<Document> documents = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        @Nullable
        private String error;
        @Nullable
        private Long replacedStale;
        private RestStatus restStatus = RestStatus.INTERNAL_SERVER_ERROR;

        public Response(@Nullable String id) {
            this.id = id;
        }

        /** A failed put with no documents, e.g. for an invalid body. */
        public static Response failed(@Nullable String id, RestStatus restStatus, String error) {
            return new Response(id).error(error).restStatus(restStatus);
        }

        @Nullable
        public String id() {
            return id;
        }

        public Status status() {
            return status;
        }

        public Response status(Status status) {
            this.status = Objects.requireNonNull(status);
            return this;
        }

        public List<Document> documents() {
            return documents;
        }

        public Response addDocument(Document document) {
            documents.add(document);
            return this;
        }

        public List<String> warnings() {
            return warnings;
        }

        public Response addWarning(String warning) {
            warnings.add(warning);
            return this;
        }

        @Nullable
        public String error() {
            return error;
        }

        public Response error(@Nullable String error) {
            this.error = error;
            return this;
        }

        @Nullable
        public Long replacedStale() {
            return replacedStale;
        }

        public Response replacedStale(@Nullable Long replacedStale) {
            this.replacedStale = replacedStale;
            return this;
        }

        public RestStatus restStatus() {
            return restStatus;
        }

        public Response restStatus(RestStatus restStatus) {
            this.restStatus = Objects.requireNonNull(restStatus);
            return this;
        }

        @Override
        public XContentBuilder toXContent(XContentBuilder builder, Params params) throws IOException {
            builder.startObject();
            innerToXContent(builder, params);
            return builder.endObject();
        }

        /** Writes the fields without the enclosing object, so a bulk item can append {@code http_status}. */
        void innerToXContent(XContentBuilder builder, Params params) throws IOException {
            if (id != null) {
                builder.field("_id", id);
            }
            builder.field("status", status.toString());
            builder.startArray("documents");
            for (Document d : documents) {
                d.toXContent(builder, params);
            }
            builder.endArray();
            builder.stringListField("warnings", warnings);
            if (error != null) {
                builder.field("error", error);
            }
            if (replacedStale != null) {
                builder.field("replaced_stale", replacedStale);
            }
        }

        @Override
        public void writeTo(StreamOutput out) throws IOException {
            TransportAction.localOnly();
        }

        @Override
        public String toString() {
            return "PutFileAction.Response[_id=" + id + ", status=" + status + ", documents=" + documents.size() + "]";
        }
    }
}
