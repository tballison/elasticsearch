# doc-ai-dev-tools

Development tools for the `_file` API proof of concept on this branch. **Not part of Elasticsearch, not for review,
not for production.** Everything here runs on localhost.

The `_file` API (`x-pack/plugin/inference`, package `file`) sends each file to a `document_extraction` inference
endpoint named `.doc-ai` and indexes what comes back. No real service returns chunks and embeddings in that shape yet,
so these tools stand in for it:

| path | what |
|---|---|
| `extract_service.py` | Stand-in for the Elastic Inference Service. Offers two endpoints. `.doc-ai` (document extraction) answers by calling a Tika server that parses, runs OCR, chunks and embeds. `.<embedding model>` (text embedding, e.g. `.jina-embeddings-v5-omni-small`) embeds text with the same model the chunks use, so an index can name one endpoint for documents and queries. Standard-library Python only. |
| `CONTRACT.md` | The request and response shapes the stand-in speaks. |
| `tika/` | `Dockerfile` that builds unmodified Apache Tika from source at a pinned ref, and its `tika-config.json`. |
| `create_embedding_endpoint.py` | Alternative to the stand-in's embedding endpoint: creates a `jinaai` text-embedding endpoint directly in Elasticsearch. |
| `test_extract.py` | Tests of the stand-in. |
| `bruno-es/` | A [Bruno](https://www.usebruno.com/) collection that walks through the `_file` API, with public sample files. |

## Run

Ports: Elasticsearch 9200, stand-in 9997, Tika 9999, sample files 9995 (one step of the collection only).

1. Tika (the first build is slow). The embeddings in the walkthrough come from Jina; the key file is mounted at run time.
   ```bash
   cd tika
   docker build -t doc-ai-tika --build-arg TIKA_REF=4.3.0-rc1 .
   docker run -d --name doc-ai-tika-chunk -p 127.0.0.1:9999:9998 \
     -v "/path/to/jina-key-file:/run/secrets/jina_api_key:ro" doc-ai-tika
   ```
2. The stand-in. `EMBEDDER=jina` sends chunk text to Jina; the default, `dummy`, keeps everything on the host and
   produces 8-dimensional test vectors.
   ```bash
   CHUNKER=tika EMBEDDER=jina JINA_API_KEY_FILE=/path/to/jina-key-file python3 -I extract_service.py
   ```
   The key file is only needed for the stand-in's own embedding endpoint (query embeddings); it is read per call and never logged.
3. Elasticsearch, from the repository root, after the stand-in is up (the node asks it for its endpoints at boot):
   ```bash
   ./gradlew run -Dtests.es.xpack.security.enabled=false -Dtests.es.xpack.license.self_generated.type=trial \
     -Dtests.es.xpack.inference.elastic.url=http://127.0.0.1:9997 \
     -Dtests.es.xpack.inference.elastic.ccm_supported_environment=false \
     -Dtests.es.xpack.inference.file.inference_id=.jina-embeddings-v5-omni-small
   ```
   `GET _inference/_all` should list `.doc-ai` and `.jina-embeddings-v5-omni-small`. The last flag makes the
   `content` field of new `_file` indices use the stand-in's embedding endpoint for queries.
4. Only if you did not pass the `file.inference_id` flag above: create the default query-side endpoint,
   `doc-ai-embeddings`, directly against Jina (must be the same model the Tika config embeds with):
   ```bash
   JINA_API_KEY_FILE=/path/to/jina-key-file python3 -I create_embedding_endpoint.py
   ```
5. Send a file:
   ```bash
   printf '{"source":{"data":"%s","filename":"testPDFVarious.pdf"}}' "$(base64 < bruno-es/samples/testPDFVarious.pdf | tr -d '\n')" > /tmp/put.json
   curl -X PUT 'localhost:9200/my-docs/_file/1' -H 'Content-Type: application/json' --data-binary @/tmp/put.json
   curl -X POST 'localhost:9200/my-docs/_search' -H 'Content-Type: application/json' \
     -d '{"query":{"match":{"content.text":"footnote"}},"_source":["title","author","page_count"]}'
   ```
   Or open `bruno-es/` in Bruno and run the folders in order; see `bruno-es/README.md`.

## Settings of the stand-in

Environment variables: `CHUNKER` (`tika` or `python`, default `tika`), `EMBEDDER` (`dummy` or `jina`, default
`dummy`), `JINA_API_KEY_FILE` (for the embedding endpoint with `EMBEDDER=jina`), `JINA_DIMS` (default 1024), `TIKA_CHUNK_URL` (default `http://127.0.0.1:9999`), `TIKA_URL` (default `http://127.0.0.1:9998`, a stock
`apache/tika` server, used by `CHUNKER=python` only), `JINA_MODEL`, `PORT` (default 9997), `MAX_BYTES`.

Tika's `dummy` engine calls back to the stand-in at `host.docker.internal:9997`, so the stand-in must be on 9997 when
`EMBEDDER=dummy` or when a request turns embeddings off.

## Tests

```bash
python3 -I test_extract.py                # against the stand-in on 9997; cases for the other chunker are skipped
CHUNKER=tika EMBEDDER=dummy PORT=9994 python3 -I extract_service.py &
EXTRACT_URL=http://127.0.0.1:9994 python3 -I test_extract.py
```

Most cases read Tika's own test documents from a Tika checkout, `TIKA_SRC` (default `~/tika`). The tests cover the
stand-in's original route (`POST /v1/document_extraction`); the Elastic Inference Service routes have no tests here.

## Known limits

- One file per extraction request.
- The response shape (`chunks`, `attachments`, `status`, base64 vectors) is a proposal, not an agreed API.
- Nothing here has been measured for size or speed.
