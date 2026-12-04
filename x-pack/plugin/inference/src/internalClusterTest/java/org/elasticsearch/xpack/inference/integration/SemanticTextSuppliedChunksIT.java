/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.inference.integration;

import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.action.bulk.BulkItemResponse;
import org.elasticsearch.action.bulk.BulkResponse;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.xcontent.support.XContentMapValues;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.license.LicenseSettings;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.rest.RestStatus;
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

import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertResponse;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * For a field the file API manages, chunks supplied in {@code _inference_fields} are checked against the document when it is
 * indexed: offsets that do not fit the text would otherwise be accepted and then fail every search that reads the document's
 * chunks. Other semantic fields are not checked.
 */
public class SemanticTextSuppliedChunksIT extends ESIntegTestCase {

    private static final String INDEX = "supplied-chunks";

    @Override
    protected Settings nodeSettings(int nodeOrdinal, Settings otherSettings) {
        return Settings.builder().put(LicenseSettings.SELF_GENERATED_LICENSE_TYPE.getKey(), "trial").build();
    }

    @Override
    protected Collection<Class<? extends Plugin>> nodePlugins() {
        return List.of(LocalStateInferencePlugin.class, TestInferenceServicePlugin.class, FakeMlPlugin.class);
    }

    public void testOffsetsAreCheckedAtIndexTime() {
        assertAcked(prepareCreate(INDEX).setMapping("""
            {"_meta":{"doc_ai":{"attachments":"separate"}},
             "properties":{"content":{"type":"semantic_text","inference_id":"unused"}}}"""));

        BulkResponse response = client().prepareBulk()
            .add(doc("ok", "\"short text\"", 0, 10))
            .add(doc("end-out-of-range", "\"short text\"", 0, 500))
            .add(doc("start-out-of-range", "\"short text\"", 50, 60))
            .add(doc("no-text", "null", 0, 5))
            .add(doc("crosses-values", "[\"ab\",\"cdef\"]", 0, 5))
            .get();

        BulkItemResponse[] items = response.getItems();
        assertFalse(items[0].getFailureMessage(), items[0].isFailed());
        for (int i = 1; i < items.length; i++) {
            assertTrue(items[i].getId(), items[i].isFailed());
            assertThat(items[i].getFailure().getStatus(), equalTo(RestStatus.BAD_REQUEST));
            assertThat(items[i].getFailure().getCause().getClass(), equalTo(ElasticsearchStatusException.class));
            assertThat(items[i].getFailureMessage(), containsString("Invalid chunks supplied for field [content]"));
        }
    }

    /**
     * In an index set up by the file API, text for the managed field is rejected unless its chunks come with it; other fields can
     * still be updated, and an index the file API did not set up behaves as before.
     */
    public void testFileManagedFieldRejectsTextWithoutChunks() throws Exception {
        String managed = "file-managed";
        assertAcked(prepareCreate(managed).setMapping("""
            {"_meta":{"doc_ai":{"attachments":"separate"}},
             "properties":{"content":{"type":"semantic_text","inference_id":"unused"},"tag":{"type":"keyword"}}}"""));
        String plain = "not-file-managed";
        assertAcked(prepareCreate(plain).setMapping("""
            {"properties":{"content":{"type":"semantic_text","inference_id":"unused"},"tag":{"type":"keyword"}}}"""));

        BulkItemResponse[] items = client().prepareBulk()
            .add(doc("1", "\"short text\"", 0, 10).index(managed))
            .add(new IndexRequest(managed).id("2").source("{\"content\":\"text only\"}", XContentType.JSON))
            .add(new IndexRequest(managed).id("3").source("{\"tag\":\"no content at all\"}", XContentType.JSON))
            .add(new IndexRequest(plain).id("1").source("{\"content\":\"text only\"}", XContentType.JSON))
            .get()
            .getItems();
        assertFalse(items[0].getFailureMessage(), items[0].isFailed());
        assertThat(items[1].getFailure().getStatus(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(items[1].getFailureMessage(), containsString("managed by the file API"));
        assertFalse(items[2].getFailureMessage(), items[2].isFailed());
        // not managed: inference is attempted as usual (and fails here only because the endpoint does not exist)
        assertThat(items[3].getFailureMessage(), containsString("Inference id [unused] not found"));

        // not managed: supplied offsets are not checked when the document is indexed, as before
        BulkItemResponse unchecked = client().prepareBulk().add(doc("2", "\"short text\"", 0, 500).index(plain)).get().getItems()[0];
        assertFalse(unchecked.getFailureMessage(), unchecked.isFailed());

        items = client().prepareBulk()
            .add(new UpdateRequest(managed, "1").doc("{\"tag\":\"x\"}", XContentType.JSON))
            .add(new UpdateRequest(managed, "1").doc("{\"content\":\"changed text\"}", XContentType.JSON))
            .get()
            .getItems();
        assertFalse(items[0].getFailureMessage(), items[0].isFailed());
        assertThat(items[1].getFailure().getStatus(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(items[1].getFailureMessage(), containsString("managed by the file API"));

        // The single-document update API keeps the managed field's chunks when the update does not touch its text. Refresh first:
        // an update that reads the document from the translog does not see its chunks (see SemanticTextBulkUpdateBeforeRefreshIT),
        // in which case this update is rejected rather than writing the document back without them.
        refresh(managed);
        client().prepareUpdate(managed, "1").setDoc("{\"tag\":\"y\"}", XContentType.JSON).get();
        assertChunkOffsets(managed, "1", 0, 10);

        ElasticsearchStatusException e = expectThrows(
            ElasticsearchStatusException.class,
            client().prepareUpdate(managed, "1").setDoc("{\"content\":\"changed text\"}", XContentType.JSON)
        );
        assertThat(e.status(), equalTo(RestStatus.BAD_REQUEST));
        assertThat(e.getMessage(), containsString("managed by the file API"));
        assertChunkOffsets(managed, "1", 0, 10);

        // new text is accepted when its chunks come with it
        refresh(managed);
        client().prepareUpdate(managed, "1").setDoc(doc("1", "\"new\"", 0, 3).source().utf8ToString(), XContentType.JSON).get();
        assertChunkOffsets(managed, "1", 0, 3);

        // not managed: the update API recomputes inference for every inference field, as before
        client().prepareBulk().add(doc("3", "\"short text\"", 0, 10).index(plain)).get();
        Exception notManaged = expectThrows(
            Exception.class,
            client().prepareUpdate(plain, "3").setDoc("{\"tag\":\"y\"}", XContentType.JSON)
        );
        assertThat(notManaged.getMessage(), containsString("Inference id [unused] not found"));
    }

    private void assertChunkOffsets(String index, String id, int start, int end) throws Exception {
        refresh(index);
        assertResponse(
            client().search(
                new SearchRequest(index).source(
                    new SearchSourceBuilder().query(QueryBuilders.idsQuery().addIds(id))
                        .fetchSource(FetchSourceContext.of(true, false, false, null, null))
                )
            ),
            response -> {
                assertThat(response.getHits().getHits().length, equalTo(1));
                Object chunks = XContentMapValues.extractValue(
                    "_inference_fields.content.inference.chunks.content",
                    response.getHits().getAt(0).getSourceAsMap()
                );
                assertThat(
                    chunks,
                    equalTo(List.of(Map.of("start_offset", start, "end_offset", end, "embeddings", List.of(1.0, 0.0, 0.0))))
                );
            }
        );
    }

    private static IndexRequest doc(String id, String contentJson, int start, int end) {
        return new IndexRequest(INDEX).id(id)
            .source(
                """
                    {"content":%s,
                     "_inference_fields":{"content":{"inference":{"inference_id":"unused",
                       "model_settings":{"task_type":"text_embedding","dimensions":3,"similarity":"cosine","element_type":"float"},
                       "chunks":{"content":[{"start_offset":%d,"end_offset":%d,"embeddings":[1,0,0]}]}}}}}""".formatted(
                    contentJson,
                    start,
                    end
                ),
                XContentType.JSON
            );
    }
}
