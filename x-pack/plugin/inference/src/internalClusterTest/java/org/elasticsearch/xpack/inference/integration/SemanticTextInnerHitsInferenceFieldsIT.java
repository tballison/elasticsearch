/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.integration;

import org.apache.lucene.search.join.ScoreMode;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.xcontent.XContentHelper;
import org.elasticsearch.common.xcontent.support.XContentMapValues;
import org.elasticsearch.index.query.InnerHitBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.license.LicenseSettings;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.fetch.subphase.FetchSourceContext;
import org.elasticsearch.test.ESIntegTestCase;
import org.elasticsearch.xcontent.XContentType;
import org.elasticsearch.xpack.inference.FakeMlPlugin;
import org.elasticsearch.xpack.inference.LocalStateInferencePlugin;
import org.elasticsearch.xpack.inference.mock.TestInferenceServicePlugin;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.action.support.WriteRequest.RefreshPolicy.IMMEDIATE;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertCheckedResponse;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code _inference_fields} requested inside the inner hits of a nested query over a field's chunks must return the
 * matching chunk itself: not the chunks before it, and not chunks of another inference field.
 */
public class SemanticTextInnerHitsInferenceFieldsIT extends ESIntegTestCase {

    private static final String INDEX = "inner-hits-inference-fields";
    private static final String CHUNKS_PATH = "content.inference.chunks";
    private static final String MODEL_SETTINGS = """
        {"task_type":"text_embedding","dimensions":3,"similarity":"cosine","element_type":"float"}""";

    @Override
    protected Settings nodeSettings(int nodeOrdinal, Settings otherSettings) {
        return Settings.builder().put(LicenseSettings.SELF_GENERATED_LICENSE_TYPE.getKey(), "trial").build();
    }

    @Override
    protected Collection<Class<? extends Plugin>> nodePlugins() {
        return List.of(LocalStateInferencePlugin.class, TestInferenceServicePlugin.class, FakeMlPlugin.class);
    }

    private void indexDocs() {
        assertAcked(prepareCreate(INDEX).setMapping("""
            {"properties":{
              "content":{"type":"semantic_text","inference_id":"unused"},
              "other":{"type":"semantic_text","inference_id":"unused"}}}"""));

        // unit vectors: under cosine a non-unit vector is not returned bit-identical
        // two documents so the second one's chunks do not start at Lucene doc 0
        indexDoc("1", """
            {"content":"alpha one. bravo two. charlie three.",
             "_inference_fields":{"content":{"inference":{"inference_id":"unused","model_settings":%s,"chunks":{"content":[
               {"start_offset":0,"end_offset":10,"embeddings":[1,0,0]},
               {"start_offset":11,"end_offset":21,"embeddings":[0,1,0]},
               {"start_offset":22,"end_offset":36,"embeddings":[0,0,1]}]}}}}}""".formatted(MODEL_SETTINGS));
        indexDoc("2", """
            {"content":"delta four. echo five.","other":"zulu.",
             "_inference_fields":{
               "content":{"inference":{"inference_id":"unused","model_settings":%s,"chunks":{"content":[
                 {"start_offset":0,"end_offset":11,"embeddings":[0,0,1]},
                 {"start_offset":12,"end_offset":22,"embeddings":[1,0,0]}]}}},
               "other":{"inference":{"inference_id":"unused","model_settings":%s,"chunks":{"other":[
                 {"start_offset":0,"end_offset":5,"embeddings":[1,1,1]}]}}}}}""".formatted(MODEL_SETTINGS, MODEL_SETTINGS));
    }

    public void testInnerHitReturnsItsOwnChunk() throws Exception {
        indexDocs();

        Map<String, List<Integer>> expectedStarts = Map.of("1", List.of(0, 11, 22), "2", List.of(0, 12));

        SearchRequest request = new SearchRequest(INDEX).source(
            new SearchSourceBuilder().fetchSource(false)
                .query(
                    QueryBuilders.nestedQuery(CHUNKS_PATH, QueryBuilders.matchAllQuery(), ScoreMode.None)
                        .innerHit(
                            new InnerHitBuilder().setSize(10)
                                .setFetchSourceContext(FetchSourceContext.DO_NOT_FETCH_SOURCE)
                                .addFetchField("_inference_fields")
                        )
                )
        );

        assertCheckedResponse(client().search(request), response -> {
            assertThat(response.toString(), response.getHits().getHits().length, equalTo(2));
            for (SearchHit hit : response.getHits().getHits()) {
                List<Integer> starts = expectedStarts.get(hit.getId());
                SearchHit[] innerHits = hit.getInnerHits().get(CHUNKS_PATH).getHits();
                assertThat(response.toString(), innerHits.length, equalTo(starts.size()));
                for (SearchHit innerHit : innerHits) {
                    Map<String, Object> rendered = XContentHelper.convertToMap(
                        XContentHelper.toXContent(innerHit, XContentType.JSON, true),
                        false,
                        XContentType.JSON
                    ).v2();
                    List<?> values = (List<?>) XContentMapValues.extractValue("fields._inference_fields", rendered);
                    assertThat(values, hasSize(1));
                    Map<?, ?> value = (Map<?, ?>) values.get(0);
                    assertThat(value.get("other"), nullValue());
                    List<?> chunks = (List<?>) XContentMapValues.extractValue("content.inference.chunks.content", asStringMap(value));
                    assertThat(chunks, hasSize(1));
                    int offset = innerHit.getNestedIdentity().getOffset();
                    assertThat(((Map<?, ?>) chunks.get(0)).get("start_offset"), equalTo(starts.get(offset)));
                }
            }
        });
    }

    /**
     * Vectors requested in {@code _source} together with nested inner hits: the top-level hit carries the supplied vectors
     * unchanged in {@code _source}, and the inner hits, which keep the value as a hit field, can still be sent between nodes.
     */
    public void testVectorsInSourceWithInnerHits() throws Exception {
        indexDocs();

        SearchRequest request = new SearchRequest(INDEX).source(
            new SearchSourceBuilder().fetchSource(FetchSourceContext.of(true, false, false, null, null))
                .query(
                    QueryBuilders.nestedQuery(CHUNKS_PATH, QueryBuilders.matchAllQuery(), ScoreMode.None)
                        .innerHit(new InnerHitBuilder().setSize(10))
                )
        );

        assertCheckedResponse(client().search(request), response -> {
            assertThat(response.toString(), response.getFailedShards(), equalTo(0));
            assertThat(response.getHits().getHits().length, equalTo(2));
            for (SearchHit hit : response.getHits().getHits()) {
                List<?> chunks = (List<?>) XContentMapValues.extractValue(
                    "_inference_fields.content.inference.chunks.content",
                    hit.getSourceAsMap()
                );
                List<List<Double>> expected = hit.getId().equals("1")
                    ? List.of(List.of(1.0, 0.0, 0.0), List.of(0.0, 1.0, 0.0), List.of(0.0, 0.0, 1.0))
                    : List.of(List.of(0.0, 0.0, 1.0), List.of(1.0, 0.0, 0.0));
                assertThat(response.toString(), chunks, hasSize(expected.size()));
                for (int i = 0; i < expected.size(); i++) {
                    assertThat(((Map<?, ?>) chunks.get(i)).get("embeddings"), equalTo(expected.get(i)));
                }
                assertThat(hit.getInnerHits().get(CHUNKS_PATH).getHits().length, equalTo(expected.size()));
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private void indexDoc(String id, String source) {
        client().prepareIndex(INDEX).setId(id).setSource(source, XContentType.JSON).setRefreshPolicy(IMMEDIATE).get();
    }
}
