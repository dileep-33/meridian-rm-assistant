# Design: Meridian RM Assistant with Accounts Specialist

## 1. Problem, non-goals, assumptions
RMs answer live calls using core-banking screens and static policy files. We build a read-only assistant that answers from live data plus cited, published policy.
Non-goals: writes of any kind, UI, external vector DB, real banking integration, cloud deployment, unbounded agent loops.
Assumptions: data is in-memory seed data; the model is openai/gpt-4o-mini via OpenRouter; the audit log is in memory and resets on gateway restart.

## 2. Responsibilities
- **Java gateway (:8080)**: bearer auth, request validation, correlation ID, 15 s timeout, error mapping, SHA-256 hash-chained audit, /ops endpoints.
- **Python orchestrator (:8090)**: input guardrail, write check, LLM router, four specialists, RAG, output guardrail, model protocol.
- **Java MCP (:8081)**: JSON-RPC tools, internal token, call context, entitlement, masking, ProfileViewed event. Java is the final enforcement point for access.

## 3. Alternatives rejected
- Python-only service: access control and audit must sit outside the LLM-facing process.
- Letting the model choose customerId: rejected (API1/BOLA); customerId always comes from the HTTP request.
- External vector DB: out of scope; with 5 documents numpy cosine similarity is enough.
- Agent loop: rejected; fixed pipeline with at most one call of each kind.

## 4. Routing, tool governance, stages
Order: auth, validation, input guardrail, write check, router, specialist. The write check is a deterministic first-word rule. The router is one LLM call. ACCOUNTS stages: INTENT_ROUTED, MCP_READ, RAG_RETRIEVED, SYNTHESIZED. The tool allowlist is enforced in Python (per specialist) and in Java (tools/list hides closeAccount, tools/call rejects it).

## 5. Retrieval
Both dataset folders are ingested at startup, one chunk per document. Files are skipped when status is not published, doc_id is missing, or the body is empty. Embeddings: fastembed BAAI/bge-small-en-v1.5, cosine similarity with numpy. POLICY and ELIGIBILITY search the whole index (top 3); ACCOUNTS searches account_policies only (top 3). Only POLICY drops low scores.

## 6. Consistency
Banking data is strongly consistent: read per request, never cached; MCP down means 503. The policy index is eventually consistent: a stale flag and a fixed note appear when it is older than POLICY_MAX_STALENESS_SECONDS.

## 7. Latency budget (15000 ms)
Gateway to orchestrator timeout is 15000 ms. ACCOUNTS makes three model calls (router, tool select, synth), each capped at 20 s by protocol but expected under 3 s; one MCP call under 100 ms; retrieval over 5 documents takes milliseconds; the embedding model is loaded at startup, not per request.

## 8. Threats
- **API1 (object-level authorization)**: entitlement is checked in MCP on every read; an unknown customer gets the same 403 as a foreign one.
- **API3 (excessive data exposure)**: MCP returns minimum fields; nationalId and dateOfBirth never leave MCP; account, email and phone are masked; output redaction.
- **Prompt injection**: input guardrail phrase list after NFKC normalisation; hidden characters blocked; the model never chooses the customer id.
- **Write escalation**: write check, read-only tools, closeAccount hidden and rejected.
- **Invented figures**: the output guardrail compares every figure to the facts and blocks ungrounded amounts.

## 9. Audit
Append-only records, each with seq, prevHash, entry and hash = SHA-256 over prevHash plus the canonical entry. Prompts are stored only as SHA-256. Every request that passes authentication and validation is audited. /ops/audit/verify recomputes the chain.

## 10. Deployment and verification
Docker Compose with gateway, orchestrator and mcp. /ops/health and /ops/ready. deploy/smoke_test.py sends an ACCOUNTS query, checks the audit record, then verifies the chain. Tests: Java under src/test/java, Python under orchestrator-service/tests.
