/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.rest;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.xcontent.ToXContentObject;
import org.elasticsearch.xcontent.json.JsonXContent;
import org.elasticsearch.xpack.inference.file.AttachmentStrategy;
import org.elasticsearch.xpack.inference.file.action.BulkFileAction;
import org.elasticsearch.xpack.inference.file.action.PutFileAction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.rest.RestRequest.Method.POST;

/**
 * {@code POST /{index}/_file/_bulk}: NDJSON pairs of {@code {"put"|"post": {"_id": ...}}} and a {@code _file} body. Only an odd number
 * of lines fails the request; any other bad pair becomes a failed item. PoC.
 */
@ServerlessScope(Scope.PUBLIC)
public class RestBulkFileAction extends AbstractFileRestHandler {

    @Override
    public String getName() {
        return "bulk_file_action";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(POST, FILE_BULK_PATH));
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        String index = restRequest.param(INDEX);
        String attachmentsParam = restRequest.param(ATTACHMENTS);
        boolean waitForCompletion = restRequest.paramAsBoolean(WAIT_FOR_COMPLETION, true);

        List<String> lines = Arrays.stream(restRequest.requiredContent().utf8ToString().split("\n"))
            .filter(l -> l.isBlank() == false)
            .toList();
        if (lines.size() % 2 != 0) {
            return respond(
                RestStatus.BAD_REQUEST,
                (ToXContentObject) (b, p) -> b.startObject().field("error", "bulk body must be pairs of action and body lines").endObject()
            );
        }

        AttachmentStrategy attachments = null;
        String attachmentsError = null;
        if (attachmentsParam != null) {
            try {
                attachments = AttachmentStrategy.fromString(attachmentsParam);
            } catch (IllegalArgumentException e) {
                // fails every item, as the prototype does
                attachmentsError = e.getMessage();
            }
        }

        List<BulkFileAction.Item> items = new ArrayList<>(lines.size() / 2);
        for (int i = 0; i < lines.size(); i += 2) {
            items.add(parseItem(index, lines.get(i), lines.get(i + 1), attachments, attachmentsError));
        }
        BulkFileAction.Request request = new BulkFileAction.Request(index, items);

        if (waitForCompletion) {
            return channel -> client.execute(BulkFileAction.INSTANCE, request, new RestToXContentListener<>(channel));
        }
        request.setShouldStoreResult(true);
        return startTask(client, BulkFileAction.INSTANCE, request);
    }

    private static BulkFileAction.Item parseItem(
        String index,
        String actionLine,
        String bodyLine,
        @Nullable AttachmentStrategy attachments,
        @Nullable String attachmentsError
    ) {
        String op = "put";
        String id = null;
        try {
            Map<String, Object> action = XContentHelper.convertToMap(JsonXContent.jsonXContent, actionLine, false);
            if (action.size() != 1) {
                throw new IllegalArgumentException("action line must have exactly one of [put, post]");
            }
            Map.Entry<String, Object> entry = action.entrySet().iterator().next();
            if ("put".equals(entry.getKey()) == false && "post".equals(entry.getKey()) == false) {
                throw new IllegalArgumentException("unknown action [" + entry.getKey() + "]");
            }
            op = entry.getKey();
            if (entry.getValue() instanceof Map<?, ?> meta && meta.get("_id") != null) {
                id = meta.get("_id").toString();
            }
            Map<String, Object> body = XContentHelper.convertToMap(JsonXContent.jsonXContent, bodyLine, false);
            PutFileAction.Request parsed = PutFileAction.parseRequest(index, id, body, null);
            if (attachmentsError != null) {
                throw new IllegalArgumentException(attachmentsError);
            }
            PutFileAction.Request request = new PutFileAction.Request(index, id, parsed.source(), parsed.fields(), attachments);
            return new BulkFileAction.Item(op, request, null);
        } catch (Exception e) {
            String message = e.getCause() == null ? e.getMessage() : e.getMessage() + ": " + e.getCause().getMessage();
            return new BulkFileAction.Item(op, null, PutFileAction.Response.failed(id, RestStatus.BAD_REQUEST, message));
        }
    }
}
