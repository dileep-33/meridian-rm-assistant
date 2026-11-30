import argparse
import json
import sys
import urllib.request
import urllib.error

ap = argparse.ArgumentParser()
ap.add_argument("--base-url", default="http://localhost:8080")
ap.add_argument("--rm-token", default="rm-secret-123")
ap.add_argument("--auditor-token", default="auditor-secret-456")
a = ap.parse_args()

CORR = "smoke-40817-001"


def call(method, path, token, body=None, headers=None):
    h = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    h.update(headers or {})
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(a.base_url + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def fail(msg):
    print("FAIL:", msg)
    sys.exit(1)


s, ready = call("GET", "/ops/ready", a.rm_token)
if s != 200 or not ready.get("ready"):
    fail(f"not ready: {ready}")

s, r = call("POST", "/v1/copilot/query", a.rm_token,
            {"customerId": "40817",
             "prompt": "What are Neha's accounts and does their balance waive the monthly checking fee?"},
            {"X-RM-Id": "rm-37", "X-Correlation-Id": CORR})
if s != 200 or r.get("agent") != "ACCOUNTS":
    fail(f"query failed: {s} {r}")
if r.get("correlationId") != CORR:
    fail("correlation id not preserved")

s, recs = call("GET", "/ops/audit/" + CORR, a.auditor_token)
if s != 200 or not recs:
    fail(f"no audit record: {s}")
e = recs[-1]["entry"]
if (e["correlationId"] != CORR or e["agent"] != "ACCOUNTS" or "getAccountSummary" not in e["tools"]
        or e["policyVersion"] != "MRD-AI-GOV-2026.10"):
    fail(f"audit entry mismatch: {e}")

s, v = call("GET", "/ops/audit/verify", a.auditor_token)
if s != 200 or not v.get("valid"):
    fail(f"audit chain invalid: {v}")

print("PASS: ready, ACCOUNTS answered, audit matched, chain valid")
