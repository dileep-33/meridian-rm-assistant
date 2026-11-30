import json
import os

import httpx


class ModelUnavailable(Exception):
    pass


def _cfg():
    base = (os.environ.get("OPENROUTER_BASE_URL", "").strip() or "https://openrouter.ai/api/v1").rstrip("/")
    model = os.environ.get("ORCH_LLM_MODEL", "").strip() or "openai/gpt-4o-mini"
    key = os.environ.get("OPENROUTER_API_KEY", "")
    return base, model, key


def model_name():
    return _cfg()[1]


def _call(corr_id, kind, system, user, tools=None, tool_choice=None):
    base, model, key = _cfg()
    print(f"ModelCall correlationId={corr_id} kind={kind}", flush=True)
    body = {"model": model, "temperature": 0,
            "messages": [{"role": "system", "content": system},
                         {"role": "user", "content": user}]}
    if tools:
        body["tools"] = tools
        body["tool_choice"] = tool_choice
    try:
        r = httpx.post(f"{base}/chat/completions", json=body,
                       headers={"Authorization": f"Bearer {key}"}, timeout=20.0)
        if r.status_code // 100 != 2:
            raise ModelUnavailable()
        return r.json()["choices"][0]["message"]
    except ModelUnavailable:
        raise
    except Exception:
        raise ModelUnavailable()


def route(corr_id, prompt):
    msg = _call(corr_id, "ROUTER",
                "ROUTER\nClassify the RM prompt. Reply with exactly one word: POLICY, TRANSACTION, "
                "ELIGIBILITY, ACCOUNTS or OUT_OF_SCOPE.\nPOLICY = general bank policy; TRANSACTION = recent "
                "transactions; ELIGIBILITY = new personal loan eligibility; ACCOUNTS = balances, fee-waiver "
                "standing, savings tier, dormancy rules; anything else OUT_OF_SCOPE.", prompt)
    label = (msg.get("content") or "").strip()
    return label if label in {"POLICY", "TRANSACTION", "ELIGIBILITY", "ACCOUNTS"} else "OUT_OF_SCOPE"


ACCOUNT_TOOL = [{"type": "function", "function": {
    "name": "getAccountSummary",
    "description": "Read account balances for a customer",
    "parameters": {"type": "object",
                   "properties": {"customerId": {"type": "string"}},
                   "required": ["customerId"]}}}]


def select_account_tool(corr_id, prompt, customer_id):
    msg = _call(corr_id, "TOOL_SELECT",
                "TOOL_SELECT\nCall getAccountSummary for the customer.",
                f"{prompt}\ncustomerId: {customer_id}", ACCOUNT_TOOL,
                {"type": "function", "function": {"name": "getAccountSummary"}})
    calls = msg.get("tool_calls") or []
    if not calls or calls[0].get("function", {}).get("name") != "getAccountSummary":
        raise ModelUnavailable()
    try:
        json.loads(calls[0]["function"].get("arguments") or "{}")
    except Exception:
        raise ModelUnavailable()


def synthesize(corr_id, question, facts_text):
    msg = _call(corr_id, "SYNTH",
                "SYNTH\nAnswer the RM's question using only the FACTS. Do not derive new figures such as "
                "differences, sums or shortfalls. Do not repeat figures that appear only in the question. "
                "Cite policy ids where relevant. Be concise.",
                f"{question}\nFACTS:\n{facts_text}")
    text = (msg.get("content") or "").strip()
    if not text:
        raise ModelUnavailable()
    return text
