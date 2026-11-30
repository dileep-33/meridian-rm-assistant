# ADR-003: ACCOUNTS agent

## Status
Accepted

## Context
RMs need balances, fee-waiver standing, savings tier and dormancy rules during live calls. Live data and policy text sit in different places, and answers must never invent figures, leak identifiers or change banking data.

## Decision
- Fixed pipeline with one call of each kind: ROUTER, TOOL_SELECT, one MCP call, one retrieval, SYNTH. No agent loop.
- The model selects the tool by function calling, but only getAccountSummary is offered. customerId always comes from the HTTP request, never from model arguments.
- Java mcp is the final enforcement point for entitlement and masking. The tool allowlist is enforced in both Python and Java, and closeAccount is hidden and rejected.
- feeWaiverEligible (checking balance >= 7500.00) and premierTier (savings > 125000.00) are computed in Python with Decimal, not by the model. The fixed payroll note is appended to every answer.
- Retrieval covers dataset/account_policies only (top 3, nothing dropped). Drafts, files without doc_id and empty files are skipped at ingestion.
- Banking data is read at request time and never cached. Policy data is eventually consistent, with a stale flag and a fixed note.
- The output guardrail blocks any figure not found in the facts and redacts identifiers.

## Alternatives rejected
- Letting the model call tools freely: risks write escalation and wrong customer access.
- Caching balances: would risk serving old values.
- External vector database: out of scope; five documents fit numpy cosine similarity.

## Consequences
Three model calls per ACCOUNTS request, within the 15000 ms gateway budget. Fee-waiver standing ignores payroll deposits, so the note is mandatory.
