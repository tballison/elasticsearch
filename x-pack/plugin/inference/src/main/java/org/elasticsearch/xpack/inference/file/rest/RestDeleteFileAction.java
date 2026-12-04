/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.file.rest;

import org.elasticsearch.client.internal.node.NodeClient;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.Scope;
import org.elasticsearch.rest.ServerlessScope;
import org.elasticsearch.rest.action.RestToXContentListener;
import org.elasticsearch.xpack.inference.file.action.DeleteFileAction;

import java.util.List;

import static org.elasticsearch.rest.RestRequest.Method.DELETE;

/** {@code DELETE /{index}/_file/{id}}. PoC. */
@ServerlessScope(Scope.PUBLIC)
public class RestDeleteFileAction extends AbstractFileRestHandler {

    @Override
    public String getName() {
        return "delete_file_action";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(DELETE, FILE_ID_PATH));
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        DeleteFileAction.Request request = new DeleteFileAction.Request(restRequest.param(INDEX), restRequest.param(ID));
        return channel -> client.execute(
            DeleteFileAction.INSTANCE,
            request,
            new RestToXContentListener<>(channel, DeleteFileAction.Response::restStatus)
        );
    }
}
