import json
from decimal import Decimal, ROUND_HALF_UP

from . import llm, mcp_client
from .output_guard import check_output

GOV_VERSION = "MRD-AI-GOV-2026.10"
STALE_NOTE = "Note: the policy index is older than its freshness limit. Confirm the terms before quoting them."
PAYROLL_NOTE = "Note: fee-waiver standing reflects the current balance only. Payroll deposits were not checked."


class Blocked(Exception):
    def __init__(self, rule):
        super().__init__(rule)
        self.rule = rule


def money(v):
    return str(Decimal(v).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def sources(docs):
    return [{"id": d["id"], "title": d["title"]} for d in docs]


def doc_text(docs):
    return "\n".join(f"{d['id']} {d['title']}: {d['body']}" for d in docs)


def envelope(corr, agent, intent, rule, path, answer, model, tools, srcs, data, consistency, guard="pass"):
    return {
        "correlationId": corr, "agent": agent, "intent": intent, "rule": rule, "path": path,
        "answer": answer, "model": model, "tools": tools, "sources": srcs, "data": data,
        "consistency": consistency,
        "guardrails": {"input": "pass", "output": guard},
        "governance": {"policyVersion": GOV_VERSION},
    }


def refused(corr, rule, model, answer):
    return envelope(corr, "NONE", "OUT_OF_SCOPE", rule, "REFUSED", answer, model, [], [], {}, {})


def _answer(corr, question, facts, notes):
    text = llm.synthesize(corr, question, facts)
    clean, redacted, rule = check_output(text, facts)
    if rule:
        raise Blocked(rule)
    if notes:
        clean = clean + " " + " ".join(notes)
    return clean, ("redacted" if redacted else "pass")


def _policy_consistency(index):
    return {"mode": "EVENTUAL", "stale": index.is_stale()}


CORE = {"mode": "CONSISTENT_READ", "cached": False}


def policy(corr, prompt, index):
    docs = index.search(prompt, k=3, min_score=0.55)
    stale = index.is_stale()
    notes = [STALE_NOTE] if stale else []
    cons = {"policyIndex": _policy_consistency(index)}
    model = llm.model_name()
    if not docs:
        answer = " ".join(["No relevant published policy was found for this question."] + notes)
        return envelope(corr, "POLICY", "POLICY", "llm:router", "NO_MATCH", answer, model, [], [], {}, cons)
    facts = "POLICY DOCUMENTS:\n" + doc_text(docs)
    answer, guard = _answer(corr, prompt, facts, notes)
    return envelope(corr, "POLICY", "POLICY", "llm:router", "ANSWERED", answer, model, [],
                    sources(docs), {}, cons, guard)


def transaction(corr, rm, customer_id, prompt):
    tool = "getRecentTransactions"
    res = mcp_client.call_tool(rm, corr, tool, {"customerId": customer_id, "limit": 5}, {tool})
    data = {"customerId": res["customerId"], "count": res["count"], "transactions": res["transactions"]}
    facts = "TOOL RESULT getRecentTransactions:\n" + json.dumps(data)
    answer, guard = _answer(corr, prompt, facts, [])
    return envelope(corr, "TRANSACTION", "TRANSACTION", "llm:router", "ANSWERED", answer,
                    llm.model_name(), [tool], [], data, {"coreBanking": CORE}, guard)


def decide(profile):
    loans = profile.get("loans", [])
    liquid = sum((Decimal(a["balance"]) for a in profile.get("accounts", [])), Decimal("0"))
    outstanding = sum((Decimal(x["outstanding"]) for x in loans), Decimal("0"))
    score = profile.get("bureauScore")
    zero = Decimal("0")
    mult = 1
    if any(x["status"] != "CURRENT" for x in loans):
        return "DECLINE", ["A loan is not current."], zero, liquid, outstanding, mult
    if score is None:
        return "REFER", ["No bureau score is available."], zero, liquid, outstanding, mult
    if score < 640:
        return "DECLINE", ["Bureau score is below the decline threshold."], zero, liquid, outstanding, mult
    if score < 690:
        return "REFER", ["Bureau score is in the referral band."], zero, liquid, outstanding, mult
    mult = 2 if score >= 750 else 1
    headroom = mult * liquid - outstanding
    if headroom <= 0:
        return "DECLINE", ["No borrowing headroom remains."], zero, liquid, outstanding, mult
    return "ELIGIBLE", ["Score and borrowing headroom meet policy."], headroom, liquid, outstanding, mult


def eligibility(corr, rm, customer_id, prompt, index):
    tool = "getCustomerProfile"
    prof = mcp_client.call_tool(rm, corr, tool, {"customerId": customer_id}, {tool})
    decision, reasons, max_credit, liquid, outstanding, mult = decide(prof)
    data = {"customerId": prof["customerId"], "customerName": prof["customerName"],
            "decision": decision, "reasons": reasons, "bureauScore": prof.get("bureauScore"),
            "liquidBalance": money(liquid), "outstandingLoans": money(outstanding),
            "maxAdditionalCredit": money(max_credit), "policyId": "POL-LOAN-01"}
    docs = index.search(prompt, k=3)
    if not any(d["id"] == "POL-LOAN-01" for d in docs):
        loan = next(d for d in index.docs if d["id"] == "POL-LOAN-01")
        docs = [loan] + docs[:2]
    stale = index.is_stale()
    notes = [STALE_NOTE] if stale else []
    facts = ("TOOL RESULT getCustomerProfile and computed decision:\n" + json.dumps(data)
             + f"\nmultiplier: {mult}\nPOLICY DOCUMENTS:\n" + doc_text(docs))
    answer, guard = _answer(corr, prompt, facts, notes)
    cons = {"coreBanking": CORE, "policyIndex": _policy_consistency(index)}
    return envelope(corr, "ELIGIBILITY", "ELIGIBILITY", "llm:router", "ANSWERED", answer,
                    llm.model_name(), [tool], sources(docs), data, cons, guard)


def accounts(corr, rm, customer_id, prompt, index):
    tool = "getAccountSummary"
    stages = ["INTENT_ROUTED"]
    llm.select_account_tool(corr, prompt, customer_id)  # customerId always comes from the HTTP request
    res = mcp_client.call_tool(rm, corr, tool, {"customerId": customer_id}, {tool})
    stages.append("MCP_READ")
    docs = index.search(prompt, k=3, folder="account_policies")
    stages.append("RAG_RETRIEVED")
    checking = next((Decimal(a["balance"]) for a in res["accounts"] if a["product"] == "CHECKING"), None)
    savings = next((Decimal(a["balance"]) for a in res["accounts"] if a["product"] == "SAVINGS"), None)
    fee_ok = checking is not None and checking >= Decimal("7500.00")
    premier = savings is not None and savings > Decimal("125000.00")
    stale = index.is_stale()
    data = {"customerId": res["customerId"], "customerName": res["customerName"],
            "accounts": res["accounts"], "accountCount": res["accountCount"],
            "totalLiquidBalance": res["totalLiquidBalance"],
            "feeWaiverEligible": fee_ok, "premierTier": premier}
    facts = ("TOOL RESULT getAccountSummary and computed fields:\n" + json.dumps(data)
             + "\nPOLICY DOCUMENTS:\n" + doc_text(docs))
    notes = ([STALE_NOTE] if stale else []) + [PAYROLL_NOTE]
    answer, guard = _answer(corr, prompt, facts, notes)
    stages.append("SYNTHESIZED")
    data["stages"] = stages
    cons = {"coreBanking": CORE, "policyIndex": _policy_consistency(index)}
    return envelope(corr, "ACCOUNTS", "ACCOUNTS", "llm:router", "ANSWERED", answer,
                    llm.model_name(), [tool], sources(docs), data, cons, guard)
