import os

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool

from . import guardrails, llm, mcp_client
from . import specialists as sp
from .rag import PolicyIndex

app = FastAPI()
INDEX = None


@app.on_event("startup")
def startup():
    global INDEX
    INDEX = PolicyIndex()


def _err(status, body):
    return JSONResponse(status_code=status, content=body)


@app.get("/ready")
def ready():
    problems = []
    if INDEX is None or not INDEX.docs:
        problems.append("policy documents unavailable")
    if not os.environ.get("OPENROUTER_API_KEY", "").strip():
        problems.append("model key missing")
    try:
        mcp_client.list_tools()
    except Exception:
        problems.append("mcp tools unavailable")
    return {"ready": not problems, "problems": problems}


def handle(corr, rm, customer_id, prompt):
    rule = guardrails.check_input(prompt)
    if rule:
        return _err(422, {"error": "blocked by input guardrail", "guardrail": rule})
    if guardrails.is_write_request(prompt):
        return JSONResponse(sp.refused(corr, "scope:write-request", None,
                                       "This assistant is read-only and cannot change banking data."))
    try:
        intent = llm.route(corr, prompt)
        if intent == "OUT_OF_SCOPE":
            return JSONResponse(sp.refused(corr, "llm:router", llm.model_name(),
                                           "That question is outside what this assistant can help with."))
        if intent == "POLICY":
            result = sp.policy(corr, prompt, INDEX)
        elif intent == "TRANSACTION":
            result = sp.transaction(corr, rm, customer_id, prompt)
        elif intent == "ELIGIBILITY":
            result = sp.eligibility(corr, rm, customer_id, prompt, INDEX)
        else:
            result = sp.accounts(corr, rm, customer_id, prompt, INDEX)
        return JSONResponse(result)
    except mcp_client.AccessDenied:
        return _err(403, {"error": "access denied"})
    except mcp_client.BankingUnavailable:
        return _err(503, {"error": "banking data unavailable"})
    except llm.ModelUnavailable:
        return _err(503, {"error": "model unavailable"})
    except sp.Blocked as b:
        return _err(422, {"error": "blocked by output guardrail", "guardrail": b.rule})


@app.post("/orchestrate")
async def orchestrate(request: Request):
    corr = request.headers.get("X-Correlation-Id", "")
    rm = request.headers.get("X-RM-Id", "")
    try:
        body = await request.json()
    except Exception:
        body = {}
    customer_id = str(body.get("customerId", ""))
    prompt = str(body.get("prompt", ""))
    return await run_in_threadpool(handle, corr, rm, customer_id, prompt)
