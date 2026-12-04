# Document AI demo (Bruno collection)

## Prerequisites

Running on localhost (start them per `../README.md`):
- Elasticsearch `:9200` built from this branch, with inference endpoint
  `doc-ai-embeddings` (jinaai, jina-embeddings-v5-omni-small) for step 06.
- Extraction service `:9997` with `CHUNKER=tika EMBEDDER=jina` (OCR needed for step 07); Tika chunking server `:9999`.
- For step 11 only: `./serve-samples.sh` (serves `samples/` on `127.0.0.1:9995`).

## Open

Bruno (tested format: Bruno 4.2.1, `.bru` files) > Open Collection > this folder. Select environment `local`.

No developer mode needed. File bytes go into JSON as base64 via a pre-request script:
`require('./lib/file').useFile('<name>')` sets `{{fileData}}` / `{{fileName}}`.
- Safe mode (default): scripts cannot read files, so it loads pre-encoded `samples/b64/<name>.js`.
  After adding or changing a file in `samples/`, run `./encode-samples.sh`.
- Developer mode: reads `{{samplesDir}}/<name>` from disk directly.

Indices: `{{index}}` = `demo-docs`, `{{flatIndex}}` = `demo-docs-flat`. Run `00 Reset demo` first to re-run.
Every request has assertions; a red test marks a failed step.

## Demo order

00. Reset: delete the demo indices.
01. Send a file, search it: one PUT of a PDF, then a lexical hit (`content.text`) with title/author/page count.
02. No setup happened: the mapping the first call created.
03. Attachments: text four zips deep inside a .docx is a hit on the attachment, linked to its file; `attachments=flatten` gives one hit.
04. Your own fields: `fields: {tenant: acme}` on the call, filter search by it.
05. Metadata: filter on a `metadata.*` key with no mapping work.
06. Vectors: a plain-language `semantic` query on `content` (no vector from the caller); which chunk matched, with its
    offsets (nested query + `inner_hits` + top-level `_inference_fields`); a chunk filter on the `embedded` locator (flattened index).
07. Scanned content: an image-only PDF; its words are searchable.
08. Replace and delete: same id, different file; stale attachment docs gone (count by `file_id` 11 -> 1); GET; DELETE.
09. Large or slow files: `wait_for_completion=false`, then poll the task.
10. Many files: `_file/_bulk` with two files, per-item results.
11. By reference: send a URL instead of bytes.

## Known gaps (prototype)

- Stock Tika gives text chunks offsets only: no `paginated.page` locator, so nothing to filter by page. The only
  locators in the demo are the `embedded` ones `_file` adds when it flattens attachments (step 06/03).
- Lexical search is on `content.text`: `match` on `content` itself is a semantic query (`content` is `semantic_text`).
- `page_count` comes back as a string in `_source` (mapped as integer).
- `title` can be an array when the file carries several title-like values (step 01 PDF).
