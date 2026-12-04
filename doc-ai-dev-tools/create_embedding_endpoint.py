"""Creates the text-embedding endpoint the file API's `content` field uses for queries.

usage: JINA_API_KEY_FILE=/path/to/keyfile python3 -I create_embedding_endpoint.py [inference_id]

The key is read from the file and sent to the local Elasticsearch node only; it is never printed.
"""
import json
import os
import sys
import urllib.error
import urllib.request

ES = os.environ.get("ES_URL", "http://127.0.0.1:9200")
MODEL = os.environ.get("JINA_MODEL", "jina-embeddings-v5-omni-small")
inference_id = sys.argv[1] if len(sys.argv) > 1 else "doc-ai-embeddings"

with open(os.environ["JINA_API_KEY_FILE"]) as f:
    key = f.read().strip()
body = {"service": "jinaai", "service_settings": {"api_key": key, "model_id": MODEL, "similarity": "cosine"}}
req = urllib.request.Request(
    "%s/_inference/text_embedding/%s" % (ES, inference_id),
    data=json.dumps(body).encode(),
    headers={"Content-Type": "application/json"},
    method="PUT",
)
try:
    r = json.load(urllib.request.urlopen(req, timeout=60))
    print(r.get("inference_id"), r.get("service"), {k: v for k, v in r.get("service_settings", {}).items() if k != "api_key"})
except urllib.error.HTTPError as e:
    print("HTTP", e.code, e.read().decode()[:300])
    sys.exit(1)
