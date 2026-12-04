# Document extraction contract (prototype)

`POST http://127.0.0.1:9997/v1/document_extraction`, JSON in, JSON out.

Elastic Inference Service shape *(added 2026-12-04, what Elasticsearch calls now)*: `POST /api/v1/document-extraction` with
`{"model": "doc-ai", "input": [{"content": {"type": "file", "format": "base64"|"url", "value": "data:...;base64,..." | "https://..."}}], "parameters": {"filename": "x.docx", ...options}}`
(exactly one input; `type` is ignored; keys of `parameters` that are options below, e.g. `embeddings`, apply). Response, following the "DocAI on EIS" deck:
```json
{"results": [{
  "content": "<container text>", "format": "markdown",
  "metadata": {"path": "", "name": "...", "title": "...", "content_type": "...", "parser": {<raw parser metadata>},
               "sha256": "...", "size": 123, "warnings": [], "skipped": [], "chunker": "tika", "took_ms": {}},
  "status": "ok | partial | failed",
  "embedding_model": "...", "embedding_dimensions": 1024,
  "chunks": [ {"start_offset": 0, "end_offset": 812, "modality": "text", "locators": {}, "embeddings": {"<model>": "<base64 of big-endian float32>"}} ],
  "attachments": [ {"content": "...", "format": "markdown", "metadata": {"path": "/1", "name": "...", "embedded_path": "...", ...}, "chunks": []} ],
  "error": "only when the extraction failed"
}]}
```
A document here is one of the `documents` below: `content` and `chunks` as they are, every other key in `metadata` (`id_path` becomes `path`,
the document's own `metadata` map becomes `parser`). The container is the result; the other documents are its flat `attachments`.
A failed extraction is a 200 with `status: "failed"` and `error`; only request-level errors (400, 413, 502, 500) are HTTP errors.
`GET /api/v2/authorizations` lists two endpoints: `.doc-ai` (`document_extraction`) and `.<embedding model>` (`text_embedding`, with similarity, dimensions and element type).
`POST /api/v1/embed/text/dense` with `{"input": ["text", ...], "model": "...", "usage_context": "search" | "ingest"}` returns `{"data": [[...], ...]}`: the same model the chunks are embedded with (Jina task `retrieval.query` for `search`, else `retrieval.passage`); deterministic test vectors with `EMBEDDER=dummy`.
Fields marked *(added)* were added after the initial shape; nothing was renamed or removed.

**Offsets are UTF-16 code units** (Java/JS string positions) into the document's `content`, in both chunker
modes, for every chunk (inline resources included: their text is part of the parent's `content`). Python: `content.encode("utf-16-le")[2*start:2*end].decode("utf-16-le")`.
They equal code-point indices only when no character outside the BMP (emoji, Gothic, ...) precedes them.

Two chunkers, chosen by the wrapper's `CHUNKER` env var; the response's `chunker` field says which ran:
- `tika` (default): Tika's `markdown-chunker` cuts each document's text and Tika's embedding engine fills the
  vectors; chunk boundaries and locators are Tika's, passed through verbatim.
- `python`: the wrapper's own chunker (page/slide/sheet/OCR-aware, dummy vectors).

## Request

```json
{
  "source": {"data": "<base64>", "filename": "x.pdf"}      // or
            {"uri": "http(s)://..."},
  "options": {"chunk_chars": 1000, "embeddings": true, "max_depth": 5, "max_documents": 1000}
}
```

| option | default | meaning |
|---|---|---|
| `chunk_chars` | 1000 | max chars per chunk (positive int). `python` only; `tika` uses the server's `maxChunkChars` (1000), which cannot be set per request |
| `embeddings` | true | attach vectors to chunks. With `tika`, false still chunks (via the local dummy engine) and omits vectors |
| `max_depth` *(added)* | 5 | embedded resources deeper than this are dropped (0 = container only) |
| `max_documents` *(added)* | 1000 | max entries in `documents`; shallowest kept, container always first |

Max input: 75 MiB decoded (`MAX_BYTES` env).

## Response

```json
{
  "status": "ok | partial | failed",
  "format": "markdown",
  "sha256": "<hex of input bytes>",
  "size": 12345,
  "chunker": "tika | python",          // (added)
  "embedding_model": "jina-embeddings-v5-omni-small | dummy-8 | null",
  "embedding_dimensions": 1024,        // (added) length of every vector; null when no vectors (or none produced)
  "error": "...",                    // (added) only when status=failed
  "warnings": [ {"id_path": "", "key": "<key>", "value": "<one line>"} ],
  "skipped": [ {"id_path": "/4", "reason": "thumbnail"} ],   // (added)
  "took_ms": {"parse": 120, "total": 130},                    // (added)
  "documents": [
    {
      "id_path": "",                 // "" for the container, "/1", "/1/3" for attachments
      "parent_id_path": null,        // null for the container
      "depth": 0,
      "resource_type": "container | attachment",
      "embedded_path": null,         // tk:embedded-resource-path
      "title": "...", "author": "...", "created": "...", "modified": "...",
      "language": "...", "page_count": "...", "content_type": "...", "name": "...",
                                     // core fields: present only if the parser gave a value
      "content": "<markdown>",
      "chunks": [
        {
          "start_offset": 0, "end_offset": 812,   // (moved from locators.text) [start, end), UTF-16 units into
                                                  // content; always (2026-12-03: no chunk carries `text`)
          "locators": { ... },                    // see "Locator schema"; omitted when empty
          "modality": "text",
          "ocr": true,               // (added) only when the chunk text came from OCR
          "producer": "jina-text",   // (added) tika: the Tika inference binding that made the chunk
          "embeddings": {"<embedding_model>": [0.1, ...]}  // only if options.embeddings
        }
      ],
      "metadata": { "<all other parser keys>": "..." }
    }
  ]
}
```

### Locator schema (the contract; Elasticsearch rejects anything else with 400)

```
locators: {
  paginated: [{page: int, bbox?: [4 floats]}],    // page is 1-based
  spatial:   [{bbox?: [4 floats], label?: string}],
  temporal:  [{start_ms: long, end_ms: long}],
  embedded:  [{id_path: string, name?: string}]
}
```
- There is no `text` locator: the chunk's `start_offset`/`end_offset` are its text position.
- `locators` is omitted when there is nothing; types with no entries are omitted.
- Any parser maps into this schema. The wrapper maps field by field (`to_schema` in `extract_service.py`):
  Tika's `text[0]` -> `start_offset`/`end_offset`; `paginated`, `spatial`, `temporal`, `embedded` copied key
  by key with type checks; unknown types, unknown keys and malformed entries are dropped and reported as an
  informational `locator_dropped` warning. The python chunker's `slide`/`sheet` still cut chunks but are not
  emitted (not in the schema); its `paginated` is.
- bbox, per Tika's javadoc: `[x0, y0, x1, y1]`, normalized to [0, 1] of the page/image, origin top-left.

### Chunks with `chunker: "tika"`
- `content` is Tika's `tk:content` from `/rmeta/.../md`, verbatim (it may start with the document title line).
- Locators are mapped from Tika's `ChunkSerializer` output (see schema). Today Tika's TEXT chunks carry only a
  text span, so they have offsets and **no `locators`: no `paginated` page**, and a chunk can span pages/slides
  (Tika breaks only at markdown headings, paragraphs and size). `ocr` is never present.
- Heading-only and empty-sheet chunks are emitted (Tika emits them); the `python` chunker drops them.
- No chunk carries its own `text` (removed 2026-12-03). INLINE resources' text is part of the parent's `content`:
  - OCR'd inline images: Tika 4.3.0 (`inlineImageText: PARENT`, the default) writes the OCR text into the
    direct parent's content only; Tika's parent chunks cover it and the image has no text or chunks of its own,
    so there is no `embedded` locator for it. Tika puts the text under the resource's `# NAME` package-entry
    heading (docx/pptx, end of body) or at the image (PDF with `extractInlineImages`).
  - Otherwise (non-OCR text such as an EMF's; OCR under `inlineImageText: IMAGE`) the wrapper splices it in — a WORKAROUND
    standing in for "OCR fill": at the end of the paragraph holding `](embedded:NAME)`, else after the `# NAME`
    package-entry heading line, else appended at the end under a line `[inline: NAME]`; moved to the end of a
    parent chunk rather than splitting it. Later parent chunks shift by the inserted length; the resource's
    chunks (boundaries and vectors from Tika, computed on the resource's text alone) get offsets into the
    parent's new `content` and an `embedded` locator `{"id_path", "name"}` (Tika's EmbeddedLocator keys; the
    one locator the wrapper adds; innermost resource only when inline is nested in inline).
- jina: `jina-embeddings-v5-omni-small`, `task: retrieval.passage`, `normalized: true` -> 1024-dim unit vectors.
  dummy: `dummy-8`, 8 dims, not normalized.

### Documents and chunks (both chunkers unless noted; locator bullets are `python` only)
- One document per container/attachment. Tika resource types other than INLINE, THUMBNAIL and RENDERING
  (ATTACHMENT, MACRO, untyped, ...) become `resource_type: "attachment"`; the original is in
  `metadata["tk:embedded-resource-type"]`.
- INLINE resources (e.g. images displayed in a document) are not documents; their text goes into the
  parent's `content` as above (deepest first: an inline inside an inline goes into that inline, which then goes
  into its parent; a parent dropped by limits is replaced by the nearest emitted ancestor).
  Untyped resources that the parent displays via `<img src="embedded:NAME">` (e.g. images in `.doc`) are treated as INLINE.
- An inline chunk also carries the parent's `paginated`/`slide`/`sheet` locator when the parent's `<img>` lies on one.
- THUMBNAIL and RENDERING resources are dropped and listed in `skipped`.
- Chunks are cut at page/slide/sheet boundaries and OCR-span boundaries, then at markdown headings,
  then paragraphs, then size. A chunk never spans two pages/slides/sheets, and is either all OCR or none.
  Empty and heading-only chunks are not emitted (the text stays in `content`).
- Content outside any page/slide/sheet (e.g. Tika's list of package entries after the last slide)
  gets no positional locator.
- `content` is Tika's XHTML converted by Tika's markdown handler; the document `<title>` line that
  `/rmeta/md` prepends is not included (it is in `title`).

### Status
- `ok`: everything extracted. May still carry informational warnings (`empty_input`, `ocr_no_text`).
- `partial`: some content missing; see `warnings`. Documents are returned.
- `failed`: the container could not be parsed and nothing was extracted. `documents` is `[]`, `error` says why.

### Warning keys
| key | meaning | makes partial |
|---|---|---|
| `tk:exception:*`, keys containing `warn`/`limit-reached` | parser key on that `id_path`; value = first line | yes |
| `max_depth`, `max_documents` | limit hit; value says how many omitted | yes |
| `empty_page_no_ocr` | PDF page with no text and no OCR | yes |
| `no_text_no_ocr` | image document with no text, OCR did not run | yes |
| `locator_markers_lost` | markdown conversion dropped boundary markers; locators may be incomplete | yes |
| `ocr_no_text` | image document, OCR ran, found nothing | no |
| `locator_dropped` | a source locator outside the schema was dropped; value gives count and examples | no |
| `empty_input` | 0-byte input | no |

## HTTP codes

| case | HTTP | body |
|---|---|---|
| ok / partial | 200 | full response |
| container parse failure (corrupt, encrypted) | 422 | full response, `status: "failed"`, `error`, `documents: []` |
| bad request: bad JSON, bad base64, no source, bad option, uri fetch failed | 400 | `{"error": "..."}` |
| input over `MAX_BYTES` (request body or uri download) | 413 | `{"error": "..."}` |
| Tika unreachable or Tika HTTP error | 502 | `{"status": "failed", "error": "..."}` |
| bug in the wrapper | 500 | `{"status": "failed", "error": "..."}` |
