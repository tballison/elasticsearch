/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.rest;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionRequest;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.ActionType;
import org.elasticsearch.action.support.SubscribableListener;
import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.common.xcontent.ParsedContentReservation;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.rest.BaseRestHandler;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.tasks.LoggingTaskListener;
import org.elasticsearch.tasks.Task;
import org.elasticsearch.xcontent.ToXContent;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.XContentBuilder;

/** Shared paths, params and response helpers of the {@code _file} REST handlers. PoC. */
abstract class AbstractFileRestHandler extends BaseRestHandler {

    static final String INDEX = "index";
    static final String ID = "id";
    static final String ATTACHMENTS = "attachments";
    static final String WAIT_FOR_COMPLETION = "wait_for_completion";
    static final String FILE_PATH = "/{" + INDEX + "}/_file";
    static final String FILE_ID_PATH = FILE_PATH + "/{" + ID + "}";
    static final String FILE_BULK_PATH = FILE_PATH + "/_bulk";

    /**
     * Starts {@code action} as a task whose result is stored (the caller must have set the request's store-result flag) and responds
     * {@code {"task": "node:id"}} right away, as reindex does for {@code wait_for_completion=false}. The result is then read with
     * {@code GET _tasks/{id}}. Responds 202 as the prototype does.
     */
    static <Req extends ActionRequest, Resp extends ActionResponse> RestChannelConsumer startTask(
        NodeClient client,
        ActionType<Resp> action,
        Req request
    ) {
        assert request.getShouldStoreResult();
        final var responseListener = new SubscribableListener<Resp>();
        // The task keeps the parsed request (possibly a large base64 body) until it ends, so it holds the request's charge.
        final Releasable hold = ParsedContentReservation.hold(client.threadPool().getThreadContext());
        final Task task;
        try {
            task = client.executeAndReturnTask(action, request, ActionListener.releaseAfter(responseListener, hold));
        } catch (Exception e) {
            // The task could not be registered, so the listener is never completed.
            hold.close();
            throw e;
        }
        responseListener.addListener(new LoggingTaskListener<>(task));
        final String taskId = client.getLocalNodeId() + ":" + task.getId();
        return channel -> {
            try (XContentBuilder builder = channel.newBuilder()) {
                builder.startObject().field("task", taskId).endObject();
                channel.sendResponse(new RestResponse(RestStatus.ACCEPTED, builder));
            }
        };
    }

    /** Responds with {@code body} and {@code status} without running any action. */
    static RestChannelConsumer respond(RestStatus status, ToXContentObject body) {
        return channel -> {
            try (XContentBuilder builder = channel.newBuilder()) {
                body.toXContent(builder, ToXContent.EMPTY_PARAMS);
                channel.sendResponse(new RestResponse(status, builder));
            }
        };
    }
}
