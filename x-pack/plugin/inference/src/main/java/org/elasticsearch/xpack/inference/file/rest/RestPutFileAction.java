/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.rest;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.common.UUIDs;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.xcontent.XContentParser;
import org.elasticsearch.xpack.inference.file.AttachmentStrategy;
import org.elasticsearch.xpack.inference.file.action.PutFileAction;

import java.util.List;
import java.util.Map;

import static org.elasticsearch.rest.RestRequest.Method.POST;
import static org.elasticsearch.rest.RestRequest.Method.PUT;

/**
 * {@code PUT|POST /{index}/_file/{id}} and {@code POST /{index}/_file}. An invalid body is a 400 in the put response shape, not an
 * Elasticsearch error, as in the prototype. PoC.
 */
@ServerlessScope(Scope.PUBLIC)
public class RestPutFileAction extends AbstractFileRestHandler {

    @Override
    public String getName() {
        return "put_file_action";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(PUT, FILE_ID_PATH), new Route(POST, FILE_ID_PATH), new Route(POST, FILE_PATH));
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        String index = restRequest.param(INDEX);
        String id = restRequest.param(ID);
        // read every param before anything can fail, so a 400 below is not masked by an unconsumed-param error
        String attachmentsParam = restRequest.param(ATTACHMENTS);
        boolean waitForCompletion = restRequest.paramAsBoolean(WAIT_FOR_COMPLETION, true);

        Map<String, Object> body = null;
        if (restRequest.hasContent()) {
            try (XContentParser parser = restRequest.contentParser()) {
                body = parser.map();
            } catch (Exception e) {
                // unparseable body is reported like a missing source, as in the prototype
                body = null;
            }
        }

        final PutFileAction.Request request;
        try {
            // body errors win over a bad attachments value, as in the prototype
            PutFileAction.Request parsed = PutFileAction.parseRequest(index, id, body, null);
            request = attachmentsParam == null
                ? parsed
                : new PutFileAction.Request(index, id, parsed.source(), parsed.fields(), AttachmentStrategy.fromString(attachmentsParam));
        } catch (IllegalArgumentException e) {
            String responseId = id == null ? UUIDs.randomBase64UUID() : id;
            return respond(RestStatus.BAD_REQUEST, PutFileAction.Response.failed(responseId, RestStatus.BAD_REQUEST, e.getMessage()));
        }

        if (waitForCompletion) {
            return channel -> client.execute(
                PutFileAction.INSTANCE,
                request,
                new RestToXContentListener<>(channel, PutFileAction.Response::restStatus)
            );
        }
        request.setShouldStoreResult(true);
        return startTask(client, PutFileAction.INSTANCE, request);
    }
}
