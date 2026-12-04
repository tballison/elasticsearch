#!/usr/bin/env python3
"""End-to-end tests for extract_service.py against running Tika + wrapper. Stdlib only.

  python3 test_extract.py            # all cases
  python3 test_extract.py -k pptx    # cases whose name contains "pptx"
  python3 test_extract.py --show FILE  # print a response summary for one file

Env: EXTRACT_URL (default http://127.0.0.1:9997), TIKA_SRC (tika checkout with test-documents).
The wrapper's CHUNKER (tika|python) is read from its responses; cases for the other mode are SKIPped.
RUN_JINA=1 adds `jina_sample`: a second wrapper with EMBEDDER=jina embeds ONE public sample
(bruno-es/samples/testPDF_twoAuthors.pdf). Every other case uses the local dummy engine.
"""
import base64
import http.client
import io
import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import zipfile
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

URL = os.environ.get("EXTRACT_URL", "http://127.0.0.1:9997")
SRC = os.environ.get("TIKA_SRC", os.path.expanduser("~/tika"))
MODS = SRC + "/tika-parsers/tika-parsers-standard/tika-parsers-standard-modules/"
HERE = os.path.dirname(os.path.abspath(__file__))
MODE = None  # set in main() from the wrapper's "chunker"
F = {
    "pdf_attach": MODS + "tika-parser-pdf-module/src/test/resources/test-documents/testPDF_childAttachments.pdf",
    "pdf": MODS + "tika-parser-pdf-module/src/test/resources/test-documents/testPDF.pdf",
    "ocr_pdf": MODS + "tika-parser-pdf-module/src/test/resources/test-documents/testOCR.pdf",
    "ocr_jpg": MODS + "tika-parser-ocr-module/src/test/resources/test-documents/testOCR.jpg",
    "ocr_rotated": MODS + "tika-parser-ocr-module/src/test/resources/test-documents/testRotated+10.png",
    "ocr_tif":MODS + "tika-parser-ocr-module/src/test/resources/test-documents/testTIFF_multipage.tif",
    "eml": MODS + "tika-parser-mail-module/src/test/resources/test-documents/testRFC822_multipart_attachments.eml",
    "msg": MODS + "tika-parser-microsoft-module/src/test/resources/test-documents/testMSG_att_doc.msg",
    "pptx": MODS + "tika-parser-microsoft-module/src/test/resources/test-documents/testPPT_embedded_two_slides.pptx",
    "xlsx": MODS + "tika-parser-microsoft-module/src/test/resources/test-documents/testEXCEL.xlsx",
    "zip": MODS + "tika-parser-pkg-module/src/test/resources/test-documents/test-documents.zip",
    "encrypted": MODS + "tika-parser-microsoft-module/src/test/resources/test-documents/testEXCEL_protected_passtika.xlsx",
}


def post(body, url=URL, timeout=600):
    raw = json.dumps(body).encode()
    req = urllib.request.Request(url + "/v1/document_extraction", data=raw,
                                 headers={"Content-Type": "application/json"}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)


def extract(data, filename, url=URL, **opts):
    return post({"source": {"data": base64.b64encode(data).decode(), "filename": filename},
                 "options": opts}, url)


def extract_file(key, **opts):
    with open(F[key], "rb") as f:
        return extract(f.read(), os.path.basename(F[key]), **opts)


def chunks(r):
    return [c for d in r["documents"] for c in d["chunks"]]


def truncated_pdf():
    with open(F["pdf"], "rb") as f:
        return f.read()[:3000]


def zip_bytes(entries):
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w") as z:
        for name, data in entries:
            z.writestr(name, data)
    return b.getvalue()


def u16slice(s, start, end):
    """Offsets are UTF-16 code units (Java string positions), not Python code points."""
    return s.encode("utf-16-le")[2 * start:2 * end].decode("utf-16-le")


def u16len(s):
    return len(s.encode("utf-16-le")) // 2


def chunk_text(c, d):
    return u16slice(d["content"], c["start_offset"], c["end_offset"])


def slices_ok(r):
    """Every chunk of every document: no own `text`, and content[start:end] (UTF-16) is non-empty."""
    n = 0
    for d in r["documents"]:
        for c in d["chunks"]:
            n += 1
            check("text" not in c, "chunk carries its own text: %s" % d["id_path"])
            check(0 <= c["start_offset"] < c["end_offset"] <= u16len(d["content"]), "bad offsets %s" % d["id_path"])
            check(chunk_text(c, d).strip(), "empty slice %s %s" % (d["id_path"], c))
    return n


def inline_chunks(d, id_path):
    return [c for c in d["chunks"] if loc(c).get("embedded", [{}])[0].get("id_path") == id_path]


TIKA_CHUNK = os.environ.get("TIKA_CHUNK_URL", "http://127.0.0.1:9999")


def tika_inline_texts(data):
    """Oracle: Tika's own chunk texts per INLINE resource (dummy engine, straight from the Tika server)."""
    req = urllib.request.Request(TIKA_CHUNK + "/rmeta/preset/dummy/md", data=data, method="PUT",
                                 headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as r:
        rmeta = json.load(r)
    return {m["tk:embedded-id-path"]: [c["text"] for c in json.loads(m.get("tk:chunks") or "[]")]
            for m in rmeta if m.get("tk:embedded-resource-type") == "INLINE"}


SCHEMA = {"paginated": {"page", "bbox"}, "spatial": {"bbox", "label"}, "temporal": {"start_ms", "end_ms"},
          "embedded": {"id_path", "name"}}


def schema_ok(c):
    """Chunk matches the Elasticsearch locator schema: offsets on the chunk, no `text` locator."""
    lc = c.get("locators", {})
    return (isinstance(c.get("start_offset"), int) and isinstance(c.get("end_offset"), int)
            and all(k in SCHEMA and v and all(set(e) <= SCHEMA[k] for e in v) for k, v in lc.items()))


def loc(c):
    return c.get("locators", {})


class Skip(Exception):
    pass


def only(mode):
    if MODE != mode:
        raise Skip("%s chunker only" % mode)


def HEADING_ONLY(c, d):
    t = chunk_text(c, d).strip()
    return t.startswith("#") and "\n" not in t


def mkpdf(pages):
    """Minimal PDF, one Helvetica line per page; "" = blank page."""
    objs = ["<< /Type /Catalog /Pages 2 0 R >>", None, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    kids = []
    for text in pages:
        stream = ("BT /F1 24 Tf 72 700 Td (%s) Tj ET" % text) if text else ""
        objs.append("<< /Length %d >>\nstream\n%s\nendstream" % (len(stream), stream))
        objs.append("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >>"
                    " /Contents %d 0 R >>" % len(objs))
        kids.append("%d 0 R" % len(objs))
    objs[1] = "<< /Type /Pages /Kids [%s] /Count %d >>" % (" ".join(kids), len(kids))
    out, offs = b"%PDF-1.4\n", []
    for i, o in enumerate(objs, 1):
        offs.append(len(out))
        out += ("%d 0 obj\n%s\nendobj\n" % (i, o)).encode()
    x = len(out)
    out += ("xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)).encode()
    out += "".join("%010d 00000 n \n" % o for o in offs).encode()
    out += ("trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, x)).encode()
    return out


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


# --- cases: return a short detail string; raise AssertionError on failure ---

def t_pdf_multipage_pages():
    only("python")
    code, r = extract_file("pdf_attach")
    check(code == 200 and r["status"] == "ok", (code, r.get("status"), r.get("warnings")))
    c = r["documents"][0]
    check(all(schema_ok(ch) for ch in c["chunks"]), "schema")
    pages = [loc(ch)["paginated"] for ch in c["chunks"]]
    check(all(len(p) == 1 for p in pages), "chunk without exactly one page")
    nums = [p[0]["page"] for p in pages]
    check(nums == sorted(nums), "pages not monotonic")
    check(len(set(nums)) == int(c["page_count"]), "distinct pages %d != page_count %s" % (len(set(nums)), c["page_count"]))
    for ch in c["chunks"]:
        check(0 <= ch["start_offset"] < ch["end_offset"] <= u16len(c["content"]), "bad offsets")
    return "%d chunks over %d pages" % (len(pages), len(set(nums)))


def t_pdf_child_attachments():
    code, r = extract_file("pdf_attach")
    docs = r["documents"]
    check(len(docs) == 3, "expected 3 documents, got %d" % len(docs))
    check(all(d["resource_type"] == "attachment" and d["parent_id_path"] == "" for d in docs[1:]), "attachment typing")
    check("Texas" in docs[2]["content"], "Unit10.doc content missing")
    return ", ".join("%s %s" % (d["id_path"] or "/", d.get("name", "")) for d in docs)


def t_ocr_pdf():
    only("python")
    t = time.monotonic()
    code, r = extract_file("ocr_pdf")
    dt = time.monotonic() - t
    ocr = [c for c in chunks(r) if c.get("ocr")]
    check(code == 200 and ocr, "no ocr chunks: %s" % r.get("warnings"))
    check("Happy New Year" in r["documents"][0]["content"], "OCR text missing")
    check(loc(ocr[0]).get("paginated") == [{"page": 1}], "ocr chunk page locator")
    return "%.2fs, ocr text=%r" % (dt, r["documents"][0]["content"].strip()[:40])


def t_ocr_image():
    only("python")
    t = time.monotonic()
    code, r = extract_file("ocr_jpg")
    dt = time.monotonic() - t
    check(code == 200 and all(c.get("ocr") for c in chunks(r)) and chunks(r), "image chunks not marked ocr")
    check("Tika" in r["documents"][0]["content"], "OCR text missing")
    return "%.2fs" % dt


def t_ocr_multipage_tiff():
    only("python")
    t = time.monotonic()
    code, r = extract_file("ocr_tif")
    check(code == 200 and chunks(r) and all(c.get("ocr") for c in chunks(r)), "tiff not OCR'd")
    return "%.2fs, %d chars" % (time.monotonic() - t, len(r["documents"][0]["content"]))


def t_ocr_image_no_text():
    code, r = extract_file("ocr_rotated")
    check(code == 200 and r["status"] == "ok" and r["documents"][0]["content"] == "", (code, r.get("status")))
    check([w["key"] for w in r["warnings"]] == ["ocr_no_text"], r["warnings"])
    return "10deg-rotated scan: empty, ocr_no_text warning, status ok"


def t_pdf_blank_page():
    only("python")
    code, r = extract(mkpdf(["Hello page one", "", "Page three text"]), "blank2.pdf")
    c = r["documents"][0]
    pages = [loc(ch)["paginated"][0]["page"] for ch in c["chunks"]]
    check(code == 200 and pages == [1, 3], "pages %s" % pages)
    # Tika OCRs the textless page (empty result), so no empty_page_no_ocr warning
    check(not r["warnings"] and r["status"] == "ok", r["warnings"])
    check(chunk_text(c["chunks"][1], c).strip() == "Page three text", "page 3 text")
    return "chunks on pages %s; page 2 OCR'd to empty, no warning" % pages


def t_empty_page_no_ocr_logic():
    only("python")
    # unit check: Tika here always OCRs textless pages, so feed events directly
    sys.path.insert(0, HERE)
    import extract_service as es
    content = "page one\n\n"
    ev = [(0, "R", {"paginated": [{"page": 1}]}), (len(content), "R", {"paginated": [{"page": 2}]})]
    w = es.empty_page_warnings("", content, ev)
    check([x["key"] for x in w] == ["empty_page_no_ocr"] and "page 2" in w[0]["value"], w)
    ev2 = ev + [(len(content), "O", None), (len(content), "E", None)]
    check(es.empty_page_warnings("", content, ev2) == [], "warned although OCR ran")
    return "unit (not end-to-end)"


def t_eml_attachments():
    code, r = extract_file("eml")
    docs = r["documents"]
    check(code == 200 and len(docs) == 3, "expected 3 documents, got %d" % len(docs))
    check([d["resource_type"] for d in docs] == ["container", "attachment", "attachment"], "typing")
    return ", ".join(d.get("name", "?") for d in docs)


def t_msg_attachments():
    code, r = extract_file("msg")
    docs = r["documents"]
    check(code == 200 and len(docs) == 3, "expected 3 documents, got %d" % len(docs))
    return ", ".join(d.get("name", "?") for d in docs)


def t_pptx_slides_inline():
    only("python")
    code, r = extract_file("pptx")
    check(code == 200, code)
    c = r["documents"][0]
    check(all(schema_ok(ch) for d in r["documents"] for ch in d["chunks"]), "schema")
    # slides still cut python chunks but are no longer locators (not in the contract schema)
    slides = [ch for ch in c["chunks"] if "embedded" not in loc(ch)]
    inl = [ch for ch in c["chunks"] if "embedded" in loc(ch)]
    slices_ok(r)
    check(inl, "no inline chunks")
    check(all(d["resource_type"] in ("container", "attachment") for d in r["documents"]), "resource_type enum")
    check(any(s["reason"] == "thumbnail" for s in r["skipped"]), "thumbnail not skipped")
    nested = [d for d in r["documents"] if d["id_path"] == "/7"]
    check(nested and any("embedded" in loc(ch) for ch in nested[0]["chunks"]),
          "nested inline (/7/8) not attached to /7")
    # untyped image in .doc, shown via <img>, is inline, not a document
    check(not any(d["id_path"] == "/13/14" for d in r["documents"]), "/13/14 emitted as document")
    doc13 = [d for d in r["documents"] if d["id_path"] == "/13"][0]
    check(any(loc(ch).get("embedded", [{}])[0].get("id_path") == "/13/14" for ch in doc13["chunks"]),
          "/13/14 not a chunk of /13")
    check(not any(HEADING_ONLY(ch, d) for d in r["documents"] for ch in d["chunks"]), "heading-only chunk")
    return "%d slide chunks, %d inline chunks, %d docs" % (len(slides), len(inl), len(r["documents"]))


def t_xlsx_sheets():
    only("python")
    code, r = extract_file("xlsx")
    c = r["documents"][0]
    check(code == 200 and c["chunks"] and all(schema_ok(ch) and not loc(ch) for ch in c["chunks"]), "locators")
    # Feuil2/Feuil3 are empty: heading-only, so no chunks; sheets cut chunks but are not locators
    texts = [chunk_text(ch, c) for ch in c["chunks"]]
    check(len(texts) == 1 and texts[0].startswith("# Feuil1"), [t[:20] for t in texts])
    check("# Feuil3" in c["content"] and "225" in c["content"], "content")
    return "1 chunk (Feuil1), no sheet locator"


def t_zip():
    only("python")
    code, r = extract_file("zip")
    check(code == 200 and len(r["documents"]) >= 10, "docs=%d" % len(r["documents"]))
    xls = [d for d in r["documents"] if d.get("name") == "testEXCEL.xls"]
    check(xls and xls[0]["chunks"] and all(schema_ok(ch) and not loc(ch) for ch in xls[0]["chunks"]),
          "schema / sheet locators")
    return "%d docs, status=%s" % (len(r["documents"]), r["status"])


def t_encrypted_container():
    code, r = extract_file("encrypted")
    check(code == 422 and r["status"] == "failed" and "encrypted" in r["error"].lower(), (code, r))
    check(r["documents"] == [], "documents not empty")
    return r["error"][:90]


def t_corrupt_container():
    code, r = extract(truncated_pdf(), "trunc.pdf")
    check(code == 422 and r["status"] == "failed" and r["error"], (code, r))
    return r["error"][:90]


def t_corrupt_attachment():
    code, r = extract(zip_bytes([("ok.txt", b"hello world"), ("bad.pdf", truncated_pdf())]), "mixed.zip")
    check(code == 200 and r["status"] == "partial", (code, r.get("status")))
    check(any(w["id_path"] == "/2" and "exception" in w["key"] for w in r["warnings"]), r["warnings"])
    check(any("hello world" in d["content"] for d in r["documents"]), "ok.txt missing")
    return "warning: %s %s" % (r["warnings"][0]["id_path"], r["warnings"][0]["key"])


def t_empty_file():
    code, r = extract(b"", "empty.txt")
    check(code == 200 and r["status"] == "ok" and len(r["documents"]) == 1, (code, r))
    check(r["documents"][0]["content"] == "" and r["size"] == 0, r)
    check(any(w["key"] == "empty_input" for w in r["warnings"]), r["warnings"])
    return "ok + empty_input warning"


def t_oversized():
    h = URL.split("//", 1)[1].split(":")
    conn = http.client.HTTPConnection(h[0], int(h[1]), timeout=10)
    conn.putrequest("POST", "/v1/document_extraction")
    conn.putheader("Content-Type", "application/json")
    conn.putheader("Content-Length", str(500 * 1024 * 1024))
    conn.endheaders()
    conn.send(b'{"source": {"data": "')
    r = conn.getresponse()
    check(r.status == 413, r.status)
    return json.load(r)["error"][:60]


def t_bad_base64():
    code, r = post({"source": {"data": "not base64!!", "filename": "x.txt"}})
    check(code == 400 and "base64" in r["error"], (code, r))
    return r["error"][:60]


def t_bad_request():
    code, r = post({"nosource": 1})
    check(code == 400, (code, r))
    return r["error"][:60]


def t_uri_source():
    d = os.path.dirname(F["eml"])

    class H(SimpleHTTPRequestHandler):
        def __init__(self, *a, **k):
            super().__init__(*a, directory=d, **k)

        def log_message(self, *a):
            pass

    srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        url = "http://127.0.0.1:%d/%s" % (srv.server_address[1], os.path.basename(F["eml"]))
        code, r = post({"source": {"uri": url}})
    finally:
        srv.shutdown()
    check(code == 200 and len(r["documents"]) == 3, (code, r.get("error")))
    return "3 docs via %s" % url.split("/")[-1]


def t_tika_unreachable():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    env = dict(os.environ, PORT=str(port), TIKA_URL="http://127.0.0.1:1", TIKA_CHUNK_URL="http://127.0.0.1:1",
               CHUNKER=MODE, EMBEDDER="dummy")
    p = subprocess.Popen([sys.executable, "-I", os.path.join(HERE, "extract_service.py")], env=env,
                         stderr=subprocess.DEVNULL)
    try:
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", port), 0.2).close()
                break
            except OSError:
                time.sleep(0.1)
        code, r = extract(b"hello", "x.txt", url="http://127.0.0.1:%d" % port)
    finally:
        p.terminate()
    check(code == 502 and r["status"] == "failed" and "unreachable" in r["error"], (code, r))
    return r["error"][:70]


def t_max_depth():
    code, r = extract_file("pptx", max_depth=0)
    check(r["status"] == "partial" and len(r["documents"]) == 1, (r["status"], len(r["documents"])))
    check(any(w["key"] == "max_depth" for w in r["warnings"]), r["warnings"])
    check(not any("embedded" in loc(c) for c in chunks(r)), "inline chunks beyond max_depth")
    return [w["value"] for w in r["warnings"] if w["key"] == "max_depth"][0]


def t_max_documents():
    code, r = extract_file("zip", max_documents=3)
    check(r["status"] == "partial" and len(r["documents"]) == 3, (r["status"], len(r["documents"])))
    check(r["documents"][0]["id_path"] == "", "container dropped")
    return [w["value"] for w in r["warnings"] if w["key"] == "max_documents"][0]


def t_bad_option():
    code, r = extract(b"hello", "x.txt", chunk_chars=0)
    check(code == 400, (code, r))
    return r["error"]


def t_chunk_offsets_roundtrip():
    only("python")
    code, r = extract_file("pdf_attach", chunk_chars=300)
    for d in r["documents"]:
        for c in d["chunks"]:
            t = chunk_text(c, d)
            check(len(t) <= 300, "chunk over chunk_chars")
            check(t.strip(), "empty chunk")
    return "%d chunks <= 300 chars" % len(chunks(r))


NON_BMP_HTML = ("<html><body><h1>Gothic \U00010330\U00010331</h1><p>%s</p>"
                "<h1>Emoji \U0001F600 section</h1><p>after the emoji \U0001F680 end</p>"
                "<h1>Tail</h1><p>plain tail text</p></body></html>") % ("x\U0001F600 " * 300)


def t_non_bmp_offsets():
    code, r = extract(NON_BMP_HTML.encode("utf-8"), "nonbmp.html")
    check(code == 200, (code, r.get("error")))
    d = r["documents"][0]
    texts = [chunk_text(c, d) for c in d["chunks"]]
    check(any(t.startswith("# Emoji \U0001F600 section") for t in texts), "no chunk starts at the Emoji heading: %r"
          % [t[:20] for t in texts])
    check(any(t.startswith("# Tail") for t in texts), "no chunk starts at the Tail heading")
    for c, t in zip(d["chunks"], texts):
        check(schema_ok(c), "schema")
        check(u16len(t) == c["end_offset"] - c["start_offset"], "length mismatch")
        check(c["end_offset"] <= u16len(d["content"]), "offset past content")
    # the same offsets used as Python code-point indices mis-slice once a non-BMP char precedes them
    tail = [c for c, t in zip(d["chunks"], texts) if t.startswith("# Tail")][0]
    check(not d["content"][tail["start_offset"]:].startswith("# Tail"), "code-point slicing should be off")
    return "%d chunks, UTF-16 slices start at headings; code-point slicing is off by %d" % (
        len(texts), u16len(d["content"]) - len(d["content"]))


def t_tika_chunks_verbatim():
    only("tika")
    code, r = extract_file("pdf_attach")
    check(code == 200 and r["status"] == "ok", (code, r.get("status"), r.get("warnings")))
    check(r["chunker"] == "tika" and r["embedding_model"] == "dummy-8" and r["embedding_dimensions"] == 8,
          (r["chunker"], r["embedding_model"], r["embedding_dimensions"]))
    n = 0
    for d in r["documents"]:
        for c in d["chunks"]:
            n += 1
            check(schema_ok(c) and "locators" not in c, "locators %s" % c.get("locators"))
            check(c.get("producer") == "dummy-text" and "ocr" not in c, c.keys())
            check(len(c["embeddings"]["dummy-8"]) == 8, "dims")
            check(0 <= c["start_offset"] < c["end_offset"] <= u16len(d["content"]), "bad offsets")
            check(c["end_offset"] - c["start_offset"] <= 1000, "chunk over maxChunkChars")
    return "%d chunks, offsets only (no locators), <= 1000 UTF-16 units" % n


def t_tika_no_page_locators():
    """Documents a Tika gap: TEXT chunks of a 2-page PDF carry no `paginated` and may span pages."""
    only("tika")
    with open(os.path.join(HERE, "bruno-es/samples/testPDFVarious.pdf"), "rb") as f:
        code, r = extract(f.read(), "testPDFVarious.pdf")
    d = r["documents"][0]
    check(code == 200 and d["page_count"] == "2", (code, d.get("page_count")))
    check(not any("paginated" in loc(c) for c in d["chunks"]), "Tika now emits paginated: update contract")
    return "%d chunk(s) over 2 pages, no paginated locator (Tika gap)" % len(d["chunks"])


def t_tika_ocr_image():
    only("tika")
    code, r = extract_file("ocr_jpg")
    check(code == 200 and chunks(r) and "Tika" in r["documents"][0]["content"], (code, r.get("warnings")))
    check(not any("ocr" in c for c in chunks(r)), "ocr flag synthesized")
    return "OCR text chunked by Tika, no ocr flag"


def t_tika_inline_and_embedded():
    only("tika")
    code, r = extract_file("pptx")
    check(code == 200, code)
    c = r["documents"][0]
    check(not any(k in loc(ch) for d in r["documents"] for ch in d["chunks"] for k in ("slide", "sheet")),
          "slide/sheet synthesized")
    inl = [ch for ch in c["chunks"] if "embedded" in loc(ch)]
    slices_ok(r)
    check(inl, "no inline chunks")
    # spliced inline chunks slice to exactly Tika's chunk text for that resource
    with open(F["pptx"], "rb") as f:
        oracle = tika_inline_texts(f.read())
    for d in r["documents"]:
        for p, texts in oracle.items():
            got = [chunk_text(ch, d) for ch in inline_chunks(d, p)]
            check(not got or got == texts, "%s in %s: %r != %r" % (p, d["id_path"], got, texts))
    check(not any(d["id_path"] == "/13/14" for d in r["documents"]), "/13/14 emitted as document")
    doc13 = [d for d in r["documents"] if d["id_path"] == "/13"][0]
    # .doc picture: typed INLINE (TIKA-5097), OCR text written into /13 by Tika (TIKA-5095), no own chunk
    check("Alfresco" in doc13["content"] and not inline_chunks(doc13, "/13/14"), "/13/14 OCR text not in /13")
    check(any(s["reason"] == "thumbnail" for s in r["skipped"]), "thumbnail not skipped")
    return "%d inline chunks on container, %d docs" % (len(inl), len(r["documents"]))


def recursive_docx_non_bmp():
    """test_recursive_embedded.docx with non-BMP text before the inline image1.emf (EMF text, not OCR)."""
    src = os.path.join(HERE, "bruno-es/samples/test_recursive_embedded.docx")
    out = io.BytesIO()
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
        for i in zin.infolist():
            b = zin.read(i.filename)
            if i.filename == "word/document.xml":
                b = b.replace(b">embed_0  <", ">embed_0 \U00010330\U0001F600 gothic<".encode())
            zout.writestr(i, b)
    return out.getvalue()


def t_inline_spliced_non_bmp():
    data = recursive_docx_non_bmp()
    code, r = extract(data, "recursive_nonbmp.docx")
    check(code == 200, (code, r.get("error")))
    n = slices_ok(r)
    c = r["documents"][0]
    check("\U0001F600" in c["content"], "non-BMP text missing")
    inl = inline_chunks(c, "/1")
    check(inl, "no chunk for inline /1")
    got = [chunk_text(ch, c) for ch in inl]
    if MODE == "tika":
        check(got == tika_inline_texts(data)["/1"], got)
    check(got == ["embed1.zip"], got)
    # placed under Tika's `# image1.emf` package-entry heading; later chunks still slice correctly
    check("# image1.emf\n\nembed1.zip\n\n# embed1.zip" in c["content"], repr(c["content"]))
    check(not c["content"][inl[0]["start_offset"]:].startswith("embed1.zip"), "code-point slicing should be off")
    if MODE == "tika":  # the python chunker drops heading-only chunks
        check(any(chunk_text(ch, c) == "# embed1.zip" for ch in c["chunks"]), "later chunk mis-sliced")
    return "%d chunks; /1 -> %r after non-BMP text" % (n, got[0])


def ocr_inline_docx():
    """Synthetic .docx: paragraph, inline picture (Tika's testOCR.jpg), paragraph."""
    with open(F["ocr_jpg"], "rb") as f:
        img = f.read()
    ns = ('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
          'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
          'xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" '
          'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
          'xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"')
    pic = ('<w:p><w:r><w:drawing><wp:inline><wp:extent cx="3000000" cy="1500000"/><wp:docPr id="1" name="P"/>'
           '<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic>'
           '<pic:nvPicPr><pic:cNvPr id="0" name="image1.jpg"/><pic:cNvPicPr/></pic:nvPicPr>'
           '<pic:blipFill><a:blip r:embed="rId5"/></pic:blipFill><pic:spPr/></pic:pic></a:graphicData>'
           '</a:graphic></wp:inline></w:drawing></w:r></w:p>')
    doc = ('<?xml version="1.0" encoding="UTF-8"?><w:document %s><w:body>'
           '<w:p><w:r><w:t>Text before the picture.</w:t></w:r></w:p>%s'
           '<w:p><w:r><w:t>Text after the picture.</w:t></w:r></w:p></w:body></w:document>') % (ns, pic)
    rels = '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">%s</Relationships>'
    rt = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/"
    return zip_bytes([
        ("[Content_Types].xml", '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
         '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
         '<Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/>'
         '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'),
        ("_rels/.rels", rels % ('<Relationship Id="rId1" Type="%sofficeDocument" Target="word/document.xml"/>' % rt)),
        ("word/document.xml", doc),
        ("word/_rels/document.xml.rels", rels % ('<Relationship Id="rId5" Type="%simage" Target="media/image1.jpg"/>' % rt)),
        ("word/media/image1.jpg", img)])


def t_ocr_inline_image_once():
    """OCR text of an inline image is in the container's content exactly once and covered by exactly one chunk,
    whether Tika inlined it (inlineImageText: PARENT, the 4.3.0 default) or the wrapper spliced it."""
    code, r = extract(ocr_inline_docx(), "ocr_inline.docx")
    check(code == 200 and len(r["documents"]) == 1, (code, r.get("error"), len(r.get("documents", []))))
    slices_ok(r)
    c = r["documents"][0]
    flat = " ".join(c["content"].split())
    check(flat.count("Apache Tika OCR Testing") == 1, repr(c["content"]))
    cover = [ch for ch in c["chunks"] if "Apache Tika OCR Testing" in " ".join(chunk_text(ch, c).split())]
    check(len(cover) == 1, "covering chunks: %d" % len(cover))
    how = "wrapper splice (embedded locator)" if inline_chunks(c, "/1") else "inlined by Tika (no own chunk)"
    return how


def t_tika_nested_inline_ocr():
    """Inline images inside attachments (pptx /7/8, /9/10, /15/16, /17/18): the attachment gets the OCR text
    once and the container only its own image4.png (TIKA-5096; before it the container got 4 stray copies)."""
    only("tika")
    code, r = extract_file("pptx")
    by = {d["id_path"]: d for d in r["documents"]}
    for p in ("/7", "/9", "/15", "/17"):
        check(by[p]["content"].count("@e Alfresco") == 1, "%s: %r" % (p, by[p]["content"][-80:]))
    n = by[""]["content"].count("@e Alfresco")
    check(n == 1, n)
    return "attachments 1 each; container 1"


def t_tika_xlsx():
    only("tika")
    code, r = extract_file("xlsx")
    c = r["documents"][0]
    check(code == 200 and "Feuil3" in c["content"] and "225" in c["content"], "content")
    check(c["chunks"] and all(schema_ok(ch) and not loc(ch) for ch in c["chunks"]), "locators")
    return "%d chunks, no sheet locators" % len(c["chunks"])


def t_embeddings_false():
    code, r = extract_file("pdf", embeddings=False)
    check(code == 200 and r["embedding_model"] is None and r["embedding_dimensions"] is None, r.get("embedding_model"))
    check(chunks(r) and not any("embeddings" in c for c in chunks(r)), "vectors present")
    return "%d chunks, no vectors" % len(chunks(r))


def t_jina_sample():
    if os.environ.get("RUN_JINA") != "1":
        raise Skip("set RUN_JINA=1 (sends one public sample to Jina)")
    only("tika")
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    env = dict(os.environ, PORT=str(port), CHUNKER="tika", EMBEDDER="jina")
    p = subprocess.Popen([sys.executable, "-I", os.path.join(HERE, "extract_service.py")], env=env,
                         stderr=subprocess.DEVNULL)
    try:
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", port), 0.2).close()
                break
            except OSError:
                time.sleep(0.1)
        with open(os.path.join(HERE, "bruno-es/samples/testPDF_twoAuthors.pdf"), "rb") as f:
            code, r = extract(f.read(), "testPDF_twoAuthors.pdf", url="http://127.0.0.1:%d" % port)
    finally:
        p.terminate()
    check(code == 200 and r["status"] == "ok", (code, r.get("status"), r.get("warnings")))
    check(r["embedding_model"] == "jina-embeddings-v5-omni-small", r["embedding_model"])
    v = chunks(r)[0]["embeddings"]["jina-embeddings-v5-omni-small"]
    norm = sum(x * x for x in v) ** 0.5
    check(len(v) == r["embedding_dimensions"] == 1024 and abs(norm - 1) < 1e-3, (len(v), norm))
    return "%s dims=%d norm=%.4f producer=%s" % (r["embedding_model"], len(v), norm, chunks(r)[0]["producer"])


CASES = [(n[2:], f) for n, f in list(globals().items()) if n.startswith("t_") and callable(f)]


def show(path):
    with open(path, "rb") as f:
        code, r = extract(f.read(), os.path.basename(path))
    print("HTTP", code, "status", r.get("status"), r.get("error", ""), "took", r.get("took_ms"))
    for w in r.get("warnings", []):
        print("  WARN", w)
    for s in r.get("skipped", []):
        print("  SKIP", s)
    for d in r.get("documents", []):
        print("doc %r %s %s name=%r chars=%d chunks=%d" % (d["id_path"], d["resource_type"], d.get("content_type"),
                                                          d.get("name"), len(d["content"]), len(d["chunks"])))
        for c in d["chunks"][:8]:
            print("   ", loc(c), "ocr" if c.get("ocr") else "", repr(chunk_text(c, d)[:70]))


def main():
    global MODE
    MODE = extract(b"probe", "probe.txt", embeddings=False)[1].get("chunker", "python")
    print("wrapper chunker: %s" % MODE)
    if "--show" in sys.argv:
        return show(sys.argv[sys.argv.index("--show") + 1])
    k = sys.argv[sys.argv.index("-k") + 1] if "-k" in sys.argv else ""
    fails = 0
    for name, fn in CASES:
        if k not in name:
            continue
        try:
            detail = fn()
            print("PASS  %-26s %s" % (name, detail))
        except Skip as e:
            print("SKIP  %-26s %s" % (name, e))
        except Exception as e:
            fails += 1
            print("FAIL  %-26s %s" % (name, repr(e)[:300]))
    print("%d failed" % fails)
    sys.exit(1 if fails else 0)


if __name__ == "__main__":
    main()
