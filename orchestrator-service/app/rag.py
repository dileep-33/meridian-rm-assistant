import os
import re
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

DATASET = Path(os.environ.get("DATASET_DIR", "dataset"))
_model = None


def _embedder():
    global _model
    if _model is None:
        from fastembed import TextEmbedding
        _model = TextEmbedding("BAAI/bge-small-en-v1.5")
    return _model


def parse_doc(path: Path):
    """Return a doc dict or None if the file must be skipped."""
    text = path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
    m = re.match(r"\s*---\s*\n(.*?)\n---\s*\n?(.*)", text, re.S)
    if not m:
        return None
    meta = {}
    for line in m.group(1).splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            meta[k.strip()] = v.strip()
    body = m.group(2).strip()
    if meta.get("status") != "published" or not meta.get("doc_id") or not body:
        return None
    return {"id": meta["doc_id"], "title": meta.get("title", ""), "body": body,
            "folder": path.parent.name}


class PolicyIndex:
    def __init__(self):
        self.docs = []
        for folder in ("account_policies", "policies"):
            for p in sorted((DATASET / folder).glob("*")):
                if p.suffix.lower() in (".md", ".txt"):
                    d = parse_doc(p)
                    if d:
                        self.docs.append(d)
        texts = [d["title"] + "\n" + d["body"] for d in self.docs]
        vecs = np.array(list(_embedder().embed(texts)), dtype=float)
        self.vecs = vecs / np.linalg.norm(vecs, axis=1, keepdims=True)
        raw = os.environ.get("POLICY_INDEXED_AT", "").strip()
        try:
            self.indexed_at = datetime.fromisoformat(raw.replace("Z", "+00:00")) if raw else None
        except ValueError:
            self.indexed_at = None
        if self.indexed_at is None:
            self.indexed_at = datetime.now(timezone.utc)
        if self.indexed_at.tzinfo is None:
            self.indexed_at = self.indexed_at.replace(tzinfo=timezone.utc)

    def search(self, query, k=3, folder=None, min_score=None):
        q = np.array(list(_embedder().embed([query])), dtype=float)[0]
        q = q / np.linalg.norm(q)
        scores = self.vecs @ q
        order = np.argsort(-scores)
        out = []
        for i in order:
            d = self.docs[i]
            if folder and d["folder"] != folder:
                continue
            if min_score is not None and scores[i] < min_score:
                continue
            out.append({**d, "score": float(scores[i])})
            if len(out) == k:
                break
        return out

    def is_stale(self):
        limit = int(os.environ.get("POLICY_MAX_STALENESS_SECONDS", "").strip() or 86400)
        age = (datetime.now(timezone.utc) - self.indexed_at).total_seconds()
        return age > limit
