import os

import httpx

ALLOWED_TOOLS = {"getAccountSummary", "getRecentTransactions", "getCustomerProfile"}


class BankingUnavailable(Exception):
    pass


class AccessDenied(Exception):
    pass


def _url():
    return os.environ.get("MCP_URL", "http://mcp:8081/mcp")


def _headers(rm_id, corr_id):
    h = {"X-Internal-Token": os.environ.get("INTERNAL_TOKEN", "")}
    if rm_id:
        h["X-RM-Id"] = rm_id
    if corr_id:
        h["X-Correlation-Id"] = corr_id
    return h


def call_tool(rm_id, corr_id, name, arguments, allowed):
    """Call one MCP tool. `allowed` is the calling specialist's own allowlist."""
    if name not in ALLOWED_TOOLS or name not in allowed:
        raise BankingUnavailable()
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": name, "arguments": arguments}}
    try:
        r = httpx.post(_url(), json=body, headers=_headers(rm_id, corr_id), timeout=5.0)
    except Exception:
        raise BankingUnavailable()
    if r.status_code // 100 != 2:
        raise BankingUnavailable()
    try:
        result = r.json()["result"]
    except Exception:
        raise BankingUnavailable()
    if result.get("isError"):
        text = ""
        try:
            text = result["content"][0]["text"]
        except Exception:
            pass
        if text == "access denied":
            raise AccessDenied()
        raise BankingUnavailable()
    try:
        return result["structuredContent"]
    except Exception:
        raise BankingUnavailable()


def list_tools():
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}
    r = httpx.post(_url(), json=body, headers=_headers("", ""), timeout=5.0)
    r.raise_for_status()
    return [t["name"] for t in r.json()["result"]["tools"]]
