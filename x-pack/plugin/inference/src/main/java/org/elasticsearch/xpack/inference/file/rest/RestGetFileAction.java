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
import org.elasticsearch.xpack.inference.file.action.GetFileAction;

import java.util.List;

import static org.elasticsearch.rest.RestRequest.Method.GET;

/** {@code GET /{index}/_file/{id}}. PoC. */
@ServerlessScope(Scope.PUBLIC)
public class RestGetFileAction extends AbstractFileRestHandler {

    @Override
    public String getName() {
        return "get_file_action";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route(GET, FILE_ID_PATH));
    }

    @Override
    protected RestChannelConsumer prepareRequest(RestRequest restRequest, NodeClient client) {
        GetFileAction.Request request = new GetFileAction.Request(restRequest.param(INDEX), restRequest.param(ID));
        return channel -> client.execute(
            GetFileAction.INSTANCE,
            request,
            new RestToXContentListener<>(channel, GetFileAction.Response::restStatus)
        );
    }
}
