#!/usr/bin/env python3
"""Stand-in for a document-extraction inference endpoint. Prototype only.

POST /v1/document_extraction
  {"source": {"data": "<base64>", "filename": "x.pdf"} | {"uri": "https://..."},
   "options": {"chunk_chars": 1000, "embeddings": true, "max_depth": 5, "max_documents": 1000}}

CHUNKER=tika (default): one Tika call, PUT /rmeta/preset/{EMBEDDER}/md on a Tika
server configured with tika/tika-config.json. Tika's markdown-chunker
cuts each document's tk:content and its embedding engine fills the vectors;
content, chunk boundaries and locators are Tika's, passed through verbatim.
EMBEDDER=jina (Jina hosted API) or dummy (Tika calls this wrapper's
POST /v1/embeddings, deterministic 8-dim vectors, nothing leaves the host).

CHUNKER=python: parses with Tika /rmeta/xml (recursive XHTML), marks
page/slide/sheet/OCR boundaries with sentinels, converts all XHTML to markdown
in one Tika /tika/md call, strips the sentinels into offsets and chunks in
Python; chunks never cross a page/slide/sheet/OCR boundary. Vectors are DUMMY.

Offsets are UTF-16 code units into `content` in both modes. See CONTRACT.md.
"""
import base64
import binascii
import hashlib
import json
import os
import re
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TIKA = os.environ.get("TIKA_URL", "http://127.0.0.1:9998")
TIKA_CHUNK = os.environ.get("TIKA_CHUNK_URL", "http://127.0.0.1:9999")
CHUNKER = os.environ.get("CHUNKER", "tika")
EMBEDDER = os.environ.get("EMBEDDER", "dummy")
# must match the jina engine's "model" in tika/tika-config.json
JINA_MODEL = os.environ.get("JINA_MODEL", "jina-embeddings-v5-omni-small")
MAX_BYTES = int(os.environ.get("MAX_BYTES", 75 * 1024 * 1024))
DUMMY_MODEL, DUMMY_DIMS = "dummy-8", 8
if CHUNKER not in ("tika", "python") or EMBEDDER not in ("jina", "dummy"):
    sys.exit("CHUNKER must be tika|python and EMBEDDER jina|dummy")
NON_BMP = re.compile("[\U00010000-\U0010FFFF]")
DEFAULTS = {"chunk_chars": 1000, "embeddings": True, "max_depth": 5, "max_documents": 1000}

# parser key -> core field; first non-empty wins
CORE = {
    "title": ["dc:title", "dc:subject"],
    "author": ["dc:creator", "meta:last-author"],
    "created": ["dcterms:created"],
    "modified": ["dcterms:modified"],
    "language": ["dc:language"],
    "page_count": ["xmpTPg:NPages", "meta:page-count"],
    "content_type": ["Content-Type"],
    "name": ["tk:resource-name", "resourceName"],
}
HEADING = re.compile(r"(?m)^#{1,6} ")
HEADING_ONLY = re.compile(r"#{1,6} [^\n]*")
IMG_RE = re.compile(r'<img [^>]*?src="embedded:([^"]+)"|\]\(embedded:([^)\s]+)\)')
# Tika resource types dropped entirely (renderings of the parent, not content)
SKIP_TYPES = {"thumbnail", "rendering"}
# warning keys that do not make the response partial
INFO_KEYS = {"empty_input", "ocr_no_text", "locator_dropped"}

MARK = "XDAIMARK%s%dX"
MARK_RE = re.compile(r"XDAIMARK([A-Z])(\d+)X\n*")
TAG_RE = re.compile(
    r'<div class="(page|sheet|slide|slide-content|ocr|package-entry|embedded)"[^>]*?(/?)>(?:<h1>(.*?)</h1>)?'
    r'|</div>|<img [^>]*?src="embedded:([^"]+)"')


class HttpError(Exception):
    def __init__(self, code, msg):
        super().__init__(msg)
        self.code = code


def fetch(source):
    if not isinstance(source, dict):
        raise HttpError(400, "source must be an object")
    if "data" in source:
        try:
            data = base64.b64decode(source["data"], validate=True)
        except (binascii.Error, TypeError, ValueError) as e:
            raise HttpError(400, "invalid base64: %s" % e)
    elif "uri" in source:
        uri = source["uri"]
        if urllib.parse.urlparse(uri).scheme not in ("http", "https"):
            raise HttpError(400, "uri scheme must be http or https")
        try:
            with urllib.request.urlopen(uri, timeout=60) as r:
                data = r.read(MAX_BYTES + 1)
        except (urllib.error.URLError, OSError) as e:
            raise HttpError(400, "could not fetch uri: %s" % e)
    else:
        raise HttpError(400, "source needs 'data' or 'uri'")
    if len(data) > MAX_BYTES:
        raise HttpError(413, "input exceeds %d bytes" % MAX_BYTES)
    return data


def tika(path, data, headers, timeout=300, base=None):
    base = base or TIKA
    req = urllib.request.Request(base + path, data=data, headers=headers, method="PUT")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.read()
    except urllib.error.HTTPError as e:
        raise HttpError(502, "tika %s returned HTTP %d" % (path, e.code))
    except (urllib.error.URLError, OSError) as e:
        raise HttpError(502, "tika unreachable at %s: %s" % (base, getattr(e, "reason", e)))


def tika_rmeta(data, filename, path="/rmeta/xml", base=None):
    headers = {"Accept": "application/json"}
    if filename:
        headers["Content-Disposition"] = "attachment; filename*=UTF-8''" + urllib.parse.quote(filename)
    return json.loads(tika(path, data, headers, base=base))


def u16(s, i):
    """Python code-point index i into s -> UTF-16 code units (Java string index)."""
    return i + sum(1 for m in NON_BMP.finditer(s, 0, i))


def py_index(s, u):
    """UTF-16 code-unit offset u into s -> Python code-point index."""
    n = 0
    for i, ch in enumerate(s):
        if n >= u:
            return i
        n += 2 if ord(ch) > 0xFFFF else 1
    return len(s)


def u16len(s):
    return len(s) + sum(1 for _ in NON_BMP.finditer(s))


def _span(c):
    t = c["locators"]["text"][0]
    return t["start_offset"], t["end_offset"]


def _shift(c, by):
    t = c["locators"]["text"][0]
    t["start_offset"] += by
    t["end_offset"] += by


def placeholder(content, name):
    """Python index where an inline resource's text belongs, or None: end of the paragraph holding
    `](embedded:NAME)` (an image reference), else end of a `# NAME` heading line (Tika's package entry)."""
    if not name:
        return None
    m = re.search(r"\]\(embedded:" + re.escape(name) + r"\)", content)
    if m is None:
        esc = "".join(re.escape(ch) if ch.isalnum() else r"\\?" + re.escape(ch) for ch in name)
        m = re.search(r"(?m)^#{1,6} " + esc + r"[ \t]*$", content)
    if m is None:
        return None
    p = content.find("\n\n", m.end())
    return p if p >= 0 else len(content.rstrip("\n"))


def splice(target, node):
    """OCR fill: put inline `node`'s text into `target["content"]` and make its chunks ordinary offset
    chunks of target. Chunks are pre-schema ({"locators": {"text": [{start_offset, end_offset}]}}),
    offsets UTF-16. Returns "placeholder" | "appended" | None (no text; chunks dropped). An OCR'd inline
    image has no text of its own (Tika 4.3.0 `inlineImageText: PARENT` writes it into the parent)."""
    text = node["content"].rstrip("\n")
    if not text.strip():
        return None
    tc, name = target["content"], node["name"]
    # WORKAROUND for inline text Tika does not inline (non-OCR text such as EMF; OCR under
    # `inlineImageText: IMAGE`)
    pos = placeholder(tc, name)
    how = "placeholder" if pos is not None else "appended"
    if pos is not None:
        u = u16(tc, pos)
        # never split a target chunk (its vector covers exactly its text): move to that chunk's end
        for c in target["chunks"]:
            s, e = _span(c)
            if s < u < e:
                u = e
        pos = py_index(tc, u)
        prefix = "\n\n"
    else:
        pos = len(tc)
        sep = "" if not tc or tc.endswith("\n\n") else "\n" if tc.endswith("\n") else "\n\n"
        prefix = sep + "[inline: %s]\n\n" % (name or node["id_path"])
    ins = prefix + text
    if pos < len(tc) and not tc[pos:].startswith("\n"):
        ins += "\n\n"
    at, n = u16(tc, pos), u16len(ins)
    base = at + u16len(prefix)
    target["content"] = tc[:pos] + ins + tc[pos:]
    for c in target["chunks"]:
        if _span(c)[0] >= at:
            _shift(c, n)
    limit = u16len(text)
    moved = []
    for c in node["chunks"]:
        s, e = _span(c)
        e = min(e, limit)
        if s >= e:
            continue
        t = c["locators"]["text"][0]
        t["start_offset"], t["end_offset"] = s + base, e + base
        if not c.pop("_inl", False):  # innermost inline names the chunk
            c["locators"].setdefault("embedded", []).append({"id_path": node["id_path"], "name": name})
        c["_inl"] = True
        moved.append(c)
    target["chunks"] = sorted(target["chunks"] + moved, key=_span)
    return how


def splice_inlines(nodes, inline, skipped):
    """nodes: id_path -> {"content", "chunks", ...} for emitted documents; inline: [(id_path, node)].
    Deepest first, so an inline inside an inline is spliced into its inline parent before that parent
    is spliced into its own parent. Returns {inline id_path: "placeholder"|"appended"}."""
    nodes = dict(nodes)
    for p, n in inline:
        n["id_path"] = p
        nodes[p] = n
    placed = {}
    for p, n in sorted(inline, key=lambda x: -x[0].count("/")):
        t = parent_of(p)
        while t is not None and t not in nodes:
            t = parent_of(t)
        if t is None:
            skipped.append({"id_path": p, "reason": "inline without emitted parent"})
            continue
        how = splice(nodes[t], n)
        if how:
            placed[p] = how
    for n in nodes.values():
        for c in n["chunks"]:
            c.pop("_inl", None)
    return placed


def decode_vector(b64):
    b = base64.b64decode(b64)
    return [float("%.9g" % x) for x in struct.unpack(">%df" % (len(b) // 4), b)]


def body_of(xhtml):
    b = xhtml.find("<body")
    if b < 0 or xhtml[b:].startswith("<body/>") or xhtml[b:].startswith("<body />"):
        return ""
    e = xhtml.rfind("</body>")
    return xhtml[xhtml.find(">", b) + 1: e if e > 0 else len(xhtml)]


def doc_kind(ctype, body):
    ct = (ctype or "").lower()
    if ct.startswith("application/pdf"):
        return "pdf"
    if "spreadsheet" in ct or "ms-excel" in ct:
        return "sheet"
    if "presentation" in ct or "ms-powerpoint" in ct:
        return "slide-ppt" if '<div class="slide">' in body else "slide-pptx"
    return None


def annotate(body, kind, marks):
    """Insert sentinel paragraphs. marks: list of (kind, payload), index = marker id.
    Returns (html, {embedded name: region}) where region is the locator dict in force."""
    out, pos, in_ocr, region, img_regions = [], 0, False, None, {}
    n_page = 0

    def put(k, payload=None):
        marks.append((k, payload))
        return "<p>" + MARK % (k, len(marks) - 1) + "</p>"

    for m in TAG_RE.finditer(body):
        cls, selfclose, h1, img = m.group(1), m.group(2), m.group(3), m.group(4)
        ins_before = ins_after = ""
        if img:
            img_regions.setdefault(img, region)
        elif cls is None:  # </div>
            if in_ocr:
                in_ocr, ins_after = False, put("E")
        elif cls == "ocr":
            ins_before = put("O")
            if selfclose:
                ins_after = put("E")
            else:
                in_ocr = True
        elif cls in ("package-entry", "embedded"):
            if region is not None:
                region, ins_before = None, put("X")
        elif kind == "pdf" and cls == "page":
            n_page += 1
            region = {"paginated": [{"page": n_page}]}
            ins_before = put("R", region)
        elif kind == "sheet" and cls in ("sheet", "page") and h1 is not None:
            region = {"sheet": [{"sheet": h1}]}
            ins_before = put("R", region)
        elif (kind == "slide-ppt" and cls == "slide") or (kind == "slide-pptx" and cls == "slide-content"):
            n_page += 1
            region = {"slide": [{"slide": n_page}]}
            ins_before = put("R", region)
        else:
            continue
        out.append(body[pos:m.start()] + ins_before)
        out.append(body[m.start():m.end()] + ins_after)
        pos = m.end()
    out.append(body[pos:])
    return "".join(out), img_regions


def to_markdown(bodies, marks):
    """Convert all annotated bodies in one Tika call. Returns per-body (content, events)."""
    html = "".join("<p>" + MARK % ("D", i) + "</p>" + b for i, b in enumerate(bodies))
    html = '<html><head><meta charset="UTF-8"></head><body>' + html + "</body></html>"
    md = tika("/tika/md", html.encode("utf-8"),
              {"Content-Type": "text/html; charset=UTF-8", "Accept": "text/plain"}).decode("utf-8")
    results = [["", []] for _ in bodies]
    cur, buf, last = None, [], 0
    seen = set()
    for m in MARK_RE.finditer(md):
        k, i = m.group(1), int(m.group(2))
        if cur is not None:
            buf.append(md[last:m.start()])
        last = m.end()
        if k == "D":
            if cur is not None:
                results[cur][0] = "".join(buf)
            cur, buf = i, []
            continue
        seen.add(i)
        if cur is not None:
            results[cur][1].append((len("".join(buf)), k, marks[i][1]))
    if cur is not None:
        buf.append(md[last:])
        results[cur][0] = "".join(buf)
    lost = sum(1 for i, (k, _) in enumerate(marks) if k != "D" and i not in seen)
    out = []
    for content, events in results:
        content = content.rstrip()
        out.append((content, [(min(p, len(content)), k, v) for p, k, v in events]))
    return out, lost


def regions(content, events):
    """[(start, end, region_locator|None, ocr)] covering content, cut at every event."""
    spans, start, region, ocr = [], 0, None, False
    for pos, k, v in events + [(len(content), None, None)]:
        if pos > start:
            spans.append((start, pos, region, ocr))
            start = pos
        if k == "R":
            region = v
        elif k == "X":
            region = None
        elif k == "O":
            ocr = True
        elif k == "E":
            ocr = False
    return spans


def chunk(text, max_chars):
    """Split on markdown headings, then paragraphs, then size. Returns [start, end)."""
    cuts = sorted({0, len(text)} | {m.start() for m in HEADING.finditer(text)})
    spans = []
    for s, e in zip(cuts, cuts[1:]):
        while e - s > max_chars:
            p = text.rfind("\n\n", s + 1, s + max_chars)
            cut = p + 2 if p > s else s + max_chars
            spans.append((s, cut))
            s = cut
        spans.append((s, e))
    # drop empty and heading-only spans (empty sheets, Tika's package-entry names)
    return [(s, e) for s, e in spans if text[s:e].strip() and not HEADING_ONLY.fullmatch(text[s:e].strip())]


def dummy_vector(text):
    h = hashlib.sha256(text.encode("utf-8")).digest()
    return [round(x / 2**31 - 1, 6) for x in struct.unpack(">%dI" % DUMMY_DIMS, h[: 4 * DUMMY_DIMS])]


def make_chunks(text, events, opts, embedded=None, parent_region=None):
    out = []
    for rs, re_, region, ocr in regions(text, events):
        for s, e in chunk(text[rs:re_], opts["chunk_chars"]):
            s, e = s + rs, e + rs
            loc = {"text": [{"start_offset": u16(text, s), "end_offset": u16(text, e)}]}
            for k, v in (region or parent_region or {}).items():
                if k in LOCATOR_SCHEMA:  # slide/sheet still cut chunks but are not contract locators
                    loc[k] = v
            if embedded:
                loc["embedded"] = [embedded]
            c = {"locators": loc, "modality": "text"}
            if ocr:
                c["ocr"] = True
            if embedded:
                c["text"] = text[s:e]  # not in the parent's content, so carried here
            if opts["embeddings"]:
                c["embeddings"] = {DUMMY_MODEL: dummy_vector(text[s:e])}
            out.append(c)
    return out


def first_line(v):
    v = v[0] if isinstance(v, list) else v
    return str(v).strip().split("\n", 1)[0][:500]


def parser_warnings(id_path, m):
    w = []
    for k, v in m.items():
        if (k.startswith("tk:exception:") and k != "tk:exception:embedded-parser") \
                or "warn" in k.lower() or "limit-reached" in k:
            w.append({"id_path": id_path, "key": k, "value": first_line(v)})
    return w


def empty_page_warnings(id_path, content, events):
    """Pages with no text where OCR did not run."""
    w, page, start, ocr_ran = [], None, 0, False
    for pos, k, v in events + [(len(content), "X", None)]:
        if k in ("R", "X"):
            if page is not None and not ocr_ran and not content[start:pos].strip():
                w.append({"id_path": id_path, "key": "empty_page_no_ocr",
                          "value": "page %d: no text extracted and OCR did not run" % page})
            page = v["paginated"][0]["page"] if k == "R" and "paginated" in v else None
            start, ocr_ran = pos, False
        elif k == "O":
            ocr_ran = True
    return w


def parent_of(id_path):
    return id_path.rsplit("/", 1)[0] if id_path else None


def _bbox(v):
    if not (isinstance(v, list) and len(v) == 4 and all(isinstance(x, (int, float)) and not isinstance(x, bool)
                                                         for x in v)):
        raise ValueError("bbox must be 4 numbers")
    return [float(x) for x in v]


def _int(v):
    if not isinstance(v, int) or isinstance(v, bool):
        raise ValueError("not an integer: %r" % (v,))
    return v


def _str(v):
    if not isinstance(v, str):
        raise ValueError("not a string: %r" % (v,))
    return v


def _paginated(e):
    out = {"page": _int(e["page"])}
    if e.get("bbox") is not None:
        out["bbox"] = _bbox(e["bbox"])
    return out


def _spatial(e):
    out = {}
    if e.get("bbox") is not None:
        out["bbox"] = _bbox(e["bbox"])
    if e.get("label") is not None:
        out["label"] = _str(e["label"])
    return out


def _temporal(e):
    return {"start_ms": _int(e["start_ms"]), "end_ms": _int(e["end_ms"])}


def _embedded(e):
    out = {"id_path": _str(e["id_path"])}
    if e.get("name") is not None:
        out["name"] = _str(e["name"])
    return out


# Elasticsearch's locator schema (CONTRACT.md): type -> per-entry mapper. Anything else is dropped.
LOCATOR_SCHEMA = {"paginated": _paginated, "spatial": _spatial, "temporal": _temporal, "embedded": _embedded}


def to_schema(c, id_path, dropped):
    """Map a chunk's source locators (Tika's ChunkSerializer shape, or the python chunker's) into the
    contract: `text` -> chunk-level start_offset/end_offset; other types field by field; unknown types,
    unknown keys and malformed entries are dropped and counted in `dropped`."""
    src = c.pop("locators", None) or {}
    out = dict(c)
    text = src.get("text") or []
    if text:
        out["start_offset"] = _int(text[0]["start_offset"])
        out["end_offset"] = _int(text[0]["end_offset"])
        if len(text) > 1:
            dropped.append("%s: %d extra text spans" % (id_path or "/", len(text) - 1))
    locators = {}
    for kind, entries in src.items():
        if kind == "text":
            continue
        fn = LOCATOR_SCHEMA.get(kind)
        if fn is None:
            dropped.append("%s: locator type %r" % (id_path or "/", kind))
            continue
        mapped = []
        for e in entries or []:
            try:
                mapped.append(fn(e))
            except (KeyError, TypeError, ValueError) as ex:
                dropped.append("%s: %s entry (%s)" % (id_path or "/", kind, ex))
        if mapped:
            locators[kind] = mapped
    if locators:
        out["locators"] = locators
    return out


def tika_chunks(m, opts):
    """Tika's tk:chunks for one document: locators verbatim (Java/UTF-16 offsets into tk:content)."""
    out, dims = [], None
    for c in json.loads(m.pop("tk:chunks", None) or "[]"):
        d = {"locators": c.get("locators", {}), "modality": c.get("modality", "text")}
        for k in ("producer", "correlator"):
            if k in c:
                d[k] = c[k]
        if c.get("text") is not None:
            d["_text"] = c["text"]  # kept only if the chunk is moved to an ancestor (inline)
        if opts["embeddings"] and c.get("vector"):
            v = decode_vector(c["vector"])
            dims = len(v)
            d["embeddings"] = {tika_model(): v}
        out.append(d)
    return out, dims


def tika_model():
    return JINA_MODEL if EMBEDDER == "jina" else DUMMY_MODEL


def core_fields(m):
    core = {}
    for field, keys in CORE.items():
        v = next((m[k] for k in keys if m.get(k)), None)
        if v is not None:
            core[field] = v
    return core


def tika_docs(entries, warnings, skipped):
    """CHUNKER=tika: content = Tika's tk:content (markdown), chunks = Tika's tk:chunks."""
    docs, by_path, inline = [], {}, []
    for e in entries:
        m, id_path, content = e["m"], e["id_path"], e["xhtml"]
        chunks = m.pop("_chunks")
        core = core_fields(m)
        if e["rtype"] == "inline":
            inline.append((e, core, chunks))
            continue
        for c in chunks:
            c.pop("_text", None)  # == content[start:end]
        if str(m.get("Content-Type", "")).startswith("image/") and not content.strip():
            pb = m.get("tk:parsed-by", [])
            ran = any("TesseractOCRParser" in p for p in (pb if isinstance(pb, list) else [pb]))
            warnings.append({"id_path": id_path, "key": "ocr_no_text" if ran else "no_text_no_ocr",
                             "value": "image: OCR ran but found no text" if ran
                             else "image: no text and OCR did not run"})
        d = {
            "id_path": id_path,
            "parent_id_path": parent_of(id_path),
            "depth": e["depth"],
            "resource_type": "container" if not id_path else "attachment",
            "embedded_path": m.get("tk:embedded-resource-path"),
            **core,
            "content": content,
            "chunks": chunks,
            "metadata": {k: v for k, v in m.items() if not k.startswith("tk:parsed-by")},
        }
        by_path[id_path] = d
        docs.append(d)
    # Tika's TEXT stage writes an inline resource's chunks on the resource itself. OCR fill: splice
    # the resource's text into its parent's content (at its placeholder, else appended) and shift the
    # chunks into the parent's offsets; `embedded` names the resource (Tika's EmbeddedLocator keys).
    nodes = []
    for e, core, chunks in inline:
        for c in chunks:
            c.pop("_text", None)
        nodes.append((e["id_path"], {"content": e["xhtml"], "chunks": chunks, "name": core.get("name")}))
    splice_inlines(by_path, nodes, skipped)
    return docs, by_path


def reshape(rmeta, opts, mode="python"):
    warnings, skipped = [], []
    entries = []
    dims = None
    for m in rmeta:
        id_path = m.get("tk:embedded-id-path", "")
        xhtml = m.pop("tk:content", "") or ""
        if mode == "tika":
            m["_chunks"], d = tika_chunks(m, opts)
            dims = d or dims
        rtype = (m.get("tk:embedded-resource-type") or ("ATTACHMENT" if id_path else "CONTAINER")).lower()
        warnings += parser_warnings(id_path, m)
        entries.append({"id_path": id_path, "m": m, "rtype": rtype, "xhtml": xhtml,
                        "depth": int(m.get("tk:embedded-depth", 0))})
    # untyped resources (e.g. images in .doc) that the parent displays via <img> are inline
    shown = {e["id_path"]: {a or b for a, b in IMG_RE.findall(e["xhtml"])} for e in entries}
    for e in entries:
        if e["id_path"] and "tk:embedded-resource-type" not in e["m"] \
                and e["m"].get("tk:resource-name") in shown.get(parent_of(e["id_path"]), ()):
            e["rtype"] = "inline"

    # limits; Tika still parsed everything, we just stop emitting
    too_deep = [e for e in entries if e["depth"] > opts["max_depth"]]
    if too_deep:
        warnings.append({"id_path": "", "key": "max_depth",
                         "value": "%d embedded resources deeper than max_depth=%d omitted"
                                  % (len(too_deep), opts["max_depth"])})
    entries = [e for e in entries if e["depth"] <= opts["max_depth"]]
    for e in entries:
        if e["rtype"] in SKIP_TYPES:
            skipped.append({"id_path": e["id_path"], "reason": e["rtype"]})
    entries = [e for e in entries if e["rtype"] not in SKIP_TYPES]
    doc_entries = [e for e in entries if e["rtype"] != "inline"]
    if len(doc_entries) > opts["max_documents"]:
        # keep the container and shallowest first
        keep = sorted(doc_entries, key=lambda e: (e["depth"], entries.index(e)))[: opts["max_documents"]]
        drop = {e["id_path"] for e in doc_entries} - {e["id_path"] for e in keep}
        warnings.append({"id_path": "", "key": "max_documents",
                         "value": "%d documents beyond max_documents=%d omitted"
                                  % (len(drop), opts["max_documents"])})
        entries = [e for e in entries if e["id_path"] not in drop]

    if mode == "tika":
        docs, by_path = tika_docs(entries, warnings, skipped)
    else:
        marks, bodies, img_regions = [], [], {}
        for e in entries:
            body = body_of(e["xhtml"])
            html, imgs = annotate(body, doc_kind(e["m"].get("Content-Type"), body), marks)
            img_regions[e["id_path"]] = imgs
            bodies.append(html)
        converted, lost = to_markdown(bodies, marks) if bodies else ([], 0)
        if lost:
            warnings.append({"id_path": "", "key": "locator_markers_lost",
                             "value": "%d page/slide/sheet/ocr markers lost in markdown conversion" % lost})

        docs, by_path, inline = [], {}, []
        for e, (content, events) in zip(entries, converted):
            m, id_path = e["m"], e["id_path"]
            core = {}
            for field, keys in CORE.items():
                v = next((m[k] for k in keys if m.get(k)), None)
                if v is not None:
                    core[field] = v
            if e["rtype"] == "inline":
                inline.append((e, core, content, events))
                continue
            if doc_kind(m.get("Content-Type"), "") == "pdf":
                warnings += empty_page_warnings(id_path, content, events)
            elif str(m.get("Content-Type", "")).startswith("image/") and not content.strip():
                ran = any(k == "O" for _, k, _ in events)
                warnings.append({"id_path": id_path, "key": "ocr_no_text" if ran else "no_text_no_ocr",
                                 "value": "image: OCR ran but found no text" if ran
                                 else "image: no text and OCR did not run"})
            d = {
                "id_path": id_path,
                "parent_id_path": parent_of(id_path),
                "depth": e["depth"],
                "resource_type": "container" if not id_path else "attachment",
                "embedded_path": m.get("tk:embedded-resource-path"),
                **core,
                "content": content,
                "chunks": make_chunks(content, events, opts),
                "metadata": {k: v for k, v in m.items() if not k.startswith("tk:parsed-by")},
            }
            by_path[id_path] = d
            docs.append(d)

        # inline resources: spliced into the parent's content, as with CHUNKER=tika
        inline_ids = {e["id_path"] for e, _, _, _ in inline}
        nodes = []
        for e, core, content, events in inline:
            p = parent_of(e["id_path"])
            while p is not None and p not in by_path and p not in inline_ids:
                p = parent_of(p)
            preg = img_regions.get(p, {}).get(core.get("name"))
            nodes.append((e["id_path"], {"content": content, "name": core.get("name"),
                                         "chunks": make_chunks(content, events, opts, parent_region=preg)}))
        splice_inlines(by_path, nodes, skipped)

    dropped = []
    for d in docs:
        d["chunks"] = [to_schema(c, d["id_path"], dropped) for c in d["chunks"]]
    if dropped:
        warnings.append({"id_path": "", "key": "locator_dropped",
                         "value": "%d locator(s) outside the contract schema dropped, e.g. %s"
                                  % (len(dropped), "; ".join(sorted(set(dropped))[:3]))})
    container = rmeta[0] if rmeta else {}
    cexc = container.get("tk:exception:container-exception")
    failed = cexc is not None and not (docs and (docs[0]["content"].strip() or len(docs) > 1))
    if failed:
        status = "failed"
    elif any(w["key"] not in INFO_KEYS for w in warnings):
        status = "partial"
    else:
        status = "ok"
    out = {"status": status, "format": "markdown", "documents": [] if failed else docs,
           "warnings": warnings, "skipped": skipped,
           "chunker": mode}
    if mode == "tika":
        out["embedding_model"] = tika_model() if opts["embeddings"] else None
        out["embedding_dimensions"] = dims if opts["embeddings"] else None
    else:
        out["embedding_model"] = DUMMY_MODEL if opts["embeddings"] else None
        out["embedding_dimensions"] = DUMMY_DIMS if opts["embeddings"] else None
    if failed:
        out["error"] = "parse failed: " + first_line(cexc)
    return out


def empty_result(filename, opts):
    doc = {"id_path": "", "parent_id_path": None, "depth": 0, "resource_type": "container",
           "embedded_path": None, "content_type": "application/octet-stream", "content": "",
           "chunks": [], "metadata": {}}
    if filename:
        doc["name"] = filename
    return {"status": "ok", "format": "markdown", "documents": [doc], "skipped": [],
            "warnings": [{"id_path": "", "key": "empty_input", "value": "0-byte input; nothing to parse"}],
            "chunker": CHUNKER,
            "embedding_model": (tika_model() if CHUNKER == "tika" else DUMMY_MODEL) if opts["embeddings"] else None,
            "embedding_dimensions": None if CHUNKER == "tika" or not opts["embeddings"] else DUMMY_DIMS}


EIS_AUTH_PATH = "/api/v2/authorizations"
EIS_EXTRACT_PATH = "/api/v1/document-extraction"
EIS_ENDPOINT_ID = ".doc-ai"
EIS_MODEL = "doc-ai"
# The text-embedding endpoint offered next to .doc-ai: the same model the documents' chunks are embedded with, so an
# index can use one endpoint id for documents and for queries.
EIS_EMBED_PATH = "/api/v1/embed/text/dense"
EMBED_MODEL, EMBED_DIMS = (JINA_MODEL, int(os.environ.get("JINA_DIMS", 1024))) if EMBEDDER == "jina" else (DUMMY_MODEL, DUMMY_DIMS)
EIS_EMBED_ID = "." + EMBED_MODEL
JINA_URL = os.environ.get("JINA_URL", "https://api.jina.ai/v1/embeddings")
JINA_KEY_FILE = os.environ.get("JINA_API_KEY_FILE")  # read per call, never logged


def embed_texts(texts, usage_context):
    """Vectors for texts from the model the documents use. Queries and passages use Jina's two retrieval tasks."""
    if EMBEDDER != "jina":
        return [dummy_vector(t) for t in texts]
    if not JINA_KEY_FILE:
        raise HttpError(500, "JINA_API_KEY_FILE is not set; the embedding endpoint needs it with EMBEDDER=jina")
    with open(JINA_KEY_FILE) as f:
        key = f.read().strip()
    body = {"model": JINA_MODEL, "input": texts, "normalized": True,
            "task": "retrieval.query" if usage_context == "search" else "retrieval.passage"}
    req = urllib.request.Request(JINA_URL, data=json.dumps(body).encode("utf-8"),
                                 headers={"Content-Type": "application/json", "Authorization": "Bearer " + key})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            data = json.load(r)["data"]
    except urllib.error.HTTPError as e:
        raise HttpError(502, "embedding service answered %d" % e.code)
    except (urllib.error.URLError, OSError, ValueError, KeyError) as e:
        raise HttpError(502, "embedding service unavailable: %s" % type(e).__name__)
    return [d["embedding"] for d in sorted(data, key=lambda d: d.get("index", 0))]


def eis_source(req):
    """{"input": [{"content": {"type", "format", "value"}}], "parameters": {"filename"}} -> our source.
    The type is ignored (the inference API only knows pdf, image, html); Tika detects the real one."""
    if len(req["input"]) != 1:
        raise ValueError("exactly one input is supported")
    c = req["input"][0]["content"]
    filename = (req.get("parameters") or {}).get("filename")
    if c.get("format") == "url":
        src = {"uri": c["value"]}
    else:
        v = c["value"]
        src = {"data": v.split(",", 1)[1] if v.startswith("data:") else v}
    if filename:
        src["filename"] = filename
    return src


def eis_doc(d):
    """One of our documents as an EIS result: content, format, chunks typed; everything else in metadata."""
    md = {k: v for k, v in d.items() if k not in ("content", "chunks", "metadata", "id_path")}
    md["path"] = d.get("id_path", "")
    if d.get("metadata"):
        md["parser"] = d["metadata"]
    r = {"content": d.get("content") or "", "format": "markdown", "metadata": md}
    if d.get("chunks"):
        r["chunks"] = [encode_vectors(c) for c in d["chunks"]]
    return r


def encode_vectors(c):
    """Vectors as base64 of big-endian float32 (what dense_vector accepts), not JSON number arrays."""
    if not isinstance(c.get("embeddings"), dict):
        return c
    c = dict(c)
    c["embeddings"] = {m: base64.b64encode(struct.pack(">%df" % len(v), *v)).decode("ascii") if isinstance(v, list) else v
                       for m, v in c["embeddings"].items()}
    return c


def eis_result(out):
    """Our response as one EIS result: the container document, with the embedded documents as a flat attachments list
    (metadata.path gives the nesting). Response-level fields (status, warnings, sha256, ...) go in the container's metadata."""
    docs = out.get("documents") or []
    r = eis_doc(docs[0]) if docs else {"content": "", "format": "markdown", "metadata": {"path": ""}}
    for k in ("sha256", "size", "warnings", "skipped", "chunker", "took_ms"):
        if out.get(k) is not None:
            r["metadata"][k] = out[k]
    # status is this service's own verdict (ok | partial | failed), a typed field: not parser output, so not in metadata
    for k in ("status", "embedding_model", "embedding_dimensions", "error"):
        if out.get(k) is not None:
            r[k] = out[k]
    if len(docs) > 1:
        r["attachments"] = [eis_doc(d) for d in docs[1:]]
    return r


def parse_opts(req):
    opts = dict(DEFAULTS)
    opts.update(req.get("options") or {})
    for k in ("chunk_chars", "max_depth", "max_documents"):
        if not isinstance(opts[k], int) or isinstance(opts[k], bool) or opts[k] < (1 if k != "max_depth" else 0):
            raise HttpError(400, "options.%s must be a %s integer" % (k, "non-negative" if k == "max_depth" else "positive"))
    return opts


class Handler(BaseHTTPRequestHandler):
    def _send(self, code, body):
        raw = json.dumps(body).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        """EIS stand-in: the endpoints this service offers, which Elasticsearch then preconfigures."""
        if self.path.split("?")[0] != EIS_AUTH_PATH:
            return self._send(404, {"error": "not found"})
        self._send(200, {"inference_endpoints": [
            {"id": EIS_ENDPOINT_ID, "model_name": EIS_MODEL,
             "task_types": {"eis": "document_extraction", "elasticsearch": "document_extraction"},
             "status": "ga", "release_date": "2026-12-04"},
            {"id": EIS_EMBED_ID, "model_name": EMBED_MODEL,
             "task_types": {"eis": "embed/text/dense", "elasticsearch": "text_embedding"},
             "status": "ga", "release_date": "2026-12-04",
             "configuration": {"similarity": "cosine", "dimensions": EMBED_DIMS, "element_type": "float"}}]})

    def do_POST(self):
        if self.path == "/v1/embeddings":
            return self._embeddings()
        if self.path == EIS_EMBED_PATH:
            return self._eis_embed()
        eis = self.path == EIS_EXTRACT_PATH
        if not eis and self.path != "/v1/document_extraction":
            return self._send(404, {"error": "not found"})
        t0 = time.monotonic()
        try:
            n = int(self.headers.get("Content-Length", 0))
            if n > MAX_BYTES * 4 // 3 + 4096:
                self.close_connection = True
                return self._send(413, {"error": "request too large (max %d bytes decoded); send a uri instead" % MAX_BYTES})
            try:
                req = json.loads(self.rfile.read(n))
                src = eis_source(req) if eis else req["source"]
            except (ValueError, KeyError, TypeError, IndexError) as e:
                raise HttpError(400, "bad request: %s" % e)
            opts = parse_opts({"options": {k: v for k, v in (req.get("parameters") or {}).items() if k in DEFAULTS}} if eis else req)
            data = fetch(src)
            filename = src.get("filename")
            if not data:
                out = empty_result(filename, opts)
            else:
                if CHUNKER == "tika":
                    # embeddings=false still needs Tika's chunks, which it writes only once embedded:
                    # use the local dummy engine so nothing is sent to Jina
                    preset = EMBEDDER if opts["embeddings"] else "dummy"
                    rmeta = tika_rmeta(data, filename, "/rmeta/preset/%s/md" % preset, TIKA_CHUNK)
                else:
                    rmeta = tika_rmeta(data, filename)
                t1 = time.monotonic()
                out = reshape(rmeta, opts, CHUNKER)
                out["took_ms"] = {"parse": int((t1 - t0) * 1000)}
            out["sha256"] = hashlib.sha256(data).hexdigest()
            out["size"] = len(data)
            out.setdefault("took_ms", {})["total"] = int((time.monotonic() - t0) * 1000)
            if eis:
                # A failed extraction is still a 200 here, so the caller gets the details instead of a bare HTTP error.
                return self._send(200, {"results": [eis_result(out)]})
            self._send(422 if out["status"] == "failed" else 200, out)
        except HttpError as e:
            body = {"error": str(e)}
            if e.code == 502:
                body["status"] = "failed"
            self._send(e.code, body)
        except Exception as e:  # our bug
            self._send(500, {"status": "failed", "error": "internal error: %r" % e})

    def _eis_embed(self):
        """EIS text embedding: {"input": [text, ...], "model", "usage_context"} -> {"data": [[...], ...]}."""
        try:
            try:
                req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
                texts = req["input"]
                if not isinstance(texts, list) or not all(isinstance(t, str) for t in texts):
                    raise ValueError("input must be a list of strings")
            except (ValueError, KeyError, TypeError) as e:
                raise HttpError(400, "bad embedding request: %s" % e)
            self._send(200, {"data": embed_texts(texts, req.get("usage_context"))})
        except HttpError as e:
            self._send(e.code, {"error": str(e)})

    def _embeddings(self):
        """OpenAI-shaped stand-in for Tika's "dummy" engine: deterministic 8-dim vectors."""
        try:
            req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            texts = req["input"]
            texts = [texts] if isinstance(texts, str) else texts
            data = [{"object": "embedding", "index": i, "embedding": dummy_vector(t if isinstance(t, str) else json.dumps(t))}
                    for i, t in enumerate(texts)]
        except (ValueError, KeyError, TypeError) as e:
            return self._send(400, {"error": "bad embeddings request: %s" % e})
        self._send(200, {"object": "list", "model": DUMMY_MODEL, "data": data})

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.address_string(), fmt % args))


if __name__ == "__main__":
    port = int(os.environ.get("PORT", 9997))
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
