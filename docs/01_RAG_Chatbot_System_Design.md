# System Design: Insurance Product RAG Chatbot

A study document. It follows the standard system-design interview flow, so you can
learn the *method* as well as this one system. Numbers marked **(assumption)** are
made up for practice. Replace them with real figures when you have them.

**How to read it:** go top to bottom once. Then close it and redraw the
architecture from memory (Section 3). That is the best test.

---

## 0. The 35-minute interview skeleton (memorize this)

| Minutes | Step | What you say |
|---|---|---|
| 0-5 | Requirements | Clarify scope, users, in/out of scope, non-functional goals |
| 5-10 | Estimates | Traffic, data size, tokens, so you know what is actually hard |
| 10-20 | High-level design | Boxes and arrows, one request end to end |
| 20-30 | Deep dives | 2-3 hardest parts (retrieval quality, ingestion, reliability) |
| 30-35 | Trade-offs, failure modes, what next | Show judgment |

Principal-level tip: **state your assumptions out loud and name the trade-off for
every choice.** Interviewers grade the reasoning, not the boxes.

---

## 1. Requirements

### 1.1 Functional (v1)
1. A customer asks questions in natural language about insurance **products**
   (auto, home, renters, etc.): what is covered, what is excluded, deductibles,
   discounts, how claims work in general.
2. Answers are **grounded in official documents**, with **citations** (document,
   section, link).
3. Answers respect **state and product** (coverage and wording differ by state).
4. Follow-up questions work ("What about for renters?").
5. If the bot is unsure, or the topic is sensitive (claim decisions, cancellations,
   complaints), it **hands off to a human agent** instead of guessing.
6. Thumbs up/down feedback on every answer.

### 1.2 Explicitly out of scope for v1 (say this in the interview)
- Anything about **a specific customer's policy or claim**. That needs login,
  authorization to personal data, and much stricter privacy and audit controls.
  It is a natural v2, and naming it shows maturity.
- Price quotes, binding coverage decisions, legal advice.
- Voice, multi-language (v2).

### 1.3 Non-functional requirements (targets, **(assumption)**)
| Area | Target |
|---|---|
| Latency | p95 time-to-first-token under 2 s; full answer streamed |
| Availability | 99.9% for the chat API; **graceful degradation** if the LLM is down |
| Accuracy | Answers grounded in sources; refuse rather than hallucinate |
| Freshness | Document change reflected in answers within 24 h |
| Security/privacy | No PII to the LLM or logs; audit trail |
| Cost | Predictable cost per conversation, with hard budget limits |
| Scale | Handle 10x peak traffic without redesign |

**Concept: functional vs non-functional requirements.** The non-functional ones
(latency, availability, cost, privacy) are what actually shape the architecture.

---

## 2. Back-of-envelope estimates (all **(assumption)**)

**Traffic**
- 50,000 conversations/day, about 6 user turns each = 300,000 chat requests/day
- Average = 300,000 / 86,400 = about **3.5 requests/second**
- Peak (say 10x average, e.g. after a TV ad) = about **35 requests/second**

**Document data**
- 2,000 documents (products x states x versions), about 15 pages each
- About 10,000 tokens per doc = 20 million tokens total
- Chunks of about 450 tokens = about **45,000 chunks**
- Embedding of 1,024 dimensions x 4 bytes = 4 KB per vector
- 45,000 x 4 KB = about **180 MB** of vectors

**What this tells you (the important part):**
> 180 MB of vectors is tiny. A single Postgres with pgvector handles this easily,
> even at 10x. **A dedicated vector database is not justified at this scale.**
> Over-engineering is a red flag in interviews. Say so explicitly.

**LLM tokens**
- Per request: about 3,000 input tokens (system prompt + 5 chunks x about 500 +
  history + question) and about 300 output tokens
- Per day: 300,000 x 3,000 = about **0.9 billion input tokens**,
  300,000 x 300 = about **90 million output tokens**
- Cost per day = (input tokens x input price) + (output tokens x output price).
  Plug in your provider's current prices. The point: **the LLM is the dominant
  cost and latency driver**, which is why caching, prompt size, and model choice
  matter.

**Latency budget (illustrative)**
| Step | Time |
|---|---|
| PII redaction + safety check | 20-50 ms |
| Query rewrite (small model, only for follow-ups) | 200-400 ms |
| Embed query | 50-100 ms |
| Hybrid retrieval (vector + keyword) | 50-100 ms |
| Rerank top 20 | 100-300 ms |
| LLM time-to-first-token | 500-1500 ms |
| **Total to first token** | **about 1-2.5 s** |

**Concept: back-of-envelope estimation.** Its job is to tell you *which parts are
hard*. Here: the LLM (cost, latency, reliability) is hard, and storage is easy.

---

## 3. High-level architecture

### 3.1 Online path (a user asks a question)

```
 User (web/mobile chat widget)
        |  HTTPS, answer streamed back via SSE
        v
 [CDN / WAF] --> [API Gateway]
                  auth, rate limit
        |
        v
 +--------------------------------+
 | Chat Service (stateless, x N)  |
 |  1. PII redact + safety check  |
 |  2. rewrite follow-up question |
 |  3. hybrid retrieve + filters  |
 |  4. rerank top 20 -> top 5     |
 |  5. build grounded prompt      |
 |  6. call LLM via gateway       |
 |  7. verify + attach citations  |
 +---+--------+--------+-------+--+
     |        |        |       |
     v        v        v       v
  Redis   Postgres  Reranker  LLM Gateway
 session  pgvector  service   timeouts,
 + cache  + full-   (model)    retries,
          text                 fallback,
                               cost tracking
                                  |
                                  v
                          LLM provider(s)
```

### 3.2 Offline path (documents get indexed)

```
 Sources: public product pages, PDFs, FAQs
        |
        v
 Crawler / Uploader --> Object store (raw files, versioned)
        |
        v   event "doc.changed" (deduped by content hash)
     [ Queue ]  --> failures --> [ Dead-letter queue ]
        |
        v
 Parser (HTML/PDF -> text + headings + tables)
        |
        v
 Chunker (section-aware, about 500 tokens)
        |
        v
 Embedder (batch)
        |
        v
 Index writer --> NEW index version (v7)
        |
        v
 Eval gate: run golden questions against v7
        |
   pass |  fail
        v    \--> keep v6 live, alert the team
 Flip alias: "live" -> v7
```

### 3.3 Key design idea: **separate the read path from the write path**
Querying (latency-sensitive, high volume) and ingestion (batch, bursty,
failure-prone) have totally different needs. They scale, fail, and deploy
independently. This is the same idea as CQRS / read-write separation.

---

## 4. Data model and APIs

### 4.1 Tables (Postgres)

```
documents(doc_id, source_url, product, state, doc_type,
          version, effective_date, content_hash, status)

chunks(chunk_id, doc_id, section_path, text, token_count,
       embedding vector(1024), tsv tsvector, metadata jsonb)
       -- index_version column or one table per index version

conversations(conv_id, anon_or_user_id, state, product_ctx, created_at)

messages(msg_id, conv_id, role, content_redacted,
         retrieved_chunk_ids, model, input_tokens, output_tokens,
         latency_ms, created_at)

feedback(msg_id, rating, comment, created_at)
```

Why store `retrieved_chunk_ids` per message: so every answer is **auditable and
debuggable** ("which sources produced this answer?").

### 4.2 APIs
```
POST /v1/chat            (streams via Server-Sent Events)
  request:  { conversation_id?, message, context: { state, product } }
  stream:   token events ...
  final:    { answer, citations: [{doc, section, url}],
              confidence, handoff: bool }

POST /v1/feedback        { message_id, rating, comment? }

Admin:
POST /v1/admin/reindex   { doc_id? }
GET  /v1/admin/index     (versions, live alias, eval scores)
```

**Why SSE (streaming):** LLMs produce tokens over several seconds. Streaming makes
the bot *feel* fast (time-to-first-token) even when the full answer takes 6 s.
SSE is simpler than WebSockets for one-way server-to-client streams.

---

## 5. Deep dives

### 5.1 Ingestion (the data-engineering heart of RAG)

**Parsing is where quality is won or lost.** PDFs with tables, multi-column
layouts, and headers/footers produce garbage text if parsed naively. Garbage
chunks mean bad retrieval, and no prompt can fix that.

**Chunking: trade-offs**
| Choice | Upside | Downside |
|---|---|---|
| Small chunks (about 200 tokens) | Precise matches | Loses surrounding context |
| Large chunks (about 1000 tokens) | More context | Noisy, costs more tokens, diluted match |
| **Section-aware, about 300-800 tokens, 10-15% overlap** (pick this) | Keeps meaning intact | Needs a decent parser |

Tricks worth knowing:
- **Prepend the heading path** to each chunk ("Auto > Coverage > Collision"). The
  chunk then carries its own context.
- **Parent-child retrieval:** match on small chunks, but send the larger parent
  section to the LLM.
- **Tables** get their own treatment (keep rows with headers, or convert to text).

**Change detection and idempotency**
- Key every document by `content_hash`. If the hash is unchanged, skip it.
- Processing the same event twice must give the same result. **Idempotency** is
  what makes retries safe.
- Failed documents go to a **dead-letter queue** and alert someone. The pipeline
  never silently drops a document.

**Blue/green indexing (important concept)**
Never re-index "in place". Build a new index version beside the live one, run the
**golden evaluation set** against it, and only then flip a `live` alias. If
quality drops, you simply don't promote it. This is the same release pattern used
for services, applied to data.

**Embedding model lock-in:** vectors from different embedding models are not
comparable. Changing the embedding model means **re-embedding everything** and
running two indexes during the switch. Record the model name and version with
every vector.

### 5.2 Retrieval (where most RAG failures actually happen)

> Most "the LLM hallucinated" bugs are really "retrieval returned the wrong
> chunks." Fix retrieval first.

**Step 1: Metadata filter first.** Filter on `state`, `product`, and effective
date *before* similarity search. Otherwise a California auto question can be
answered from a Texas renters document. Filtering is cheap and removes a whole
class of wrong answers.

**Step 2: Hybrid search = vector + keyword**
- Vector search finds *meaning* ("fender bender" is close to "minor collision").
- Keyword search (BM25 / Postgres full-text) finds *exact terms* (form numbers,
  "SR-22", coverage codes) that embeddings often miss.
- Combine rankings with **Reciprocal Rank Fusion (RRF)**:
  `score(doc) = sum over each ranking of 1 / (k + rank)`, with `k` around 60. It
  needs no score calibration between the two systems.

**Step 3: Rerank.** Take the top 20 candidates and score each (question, chunk)
pair with a **cross-encoder** reranker. It is slower but far more accurate than
vector distance alone. Keep the top 5.
Trade-off: adds roughly 100-300 ms. Worth it for accuracy.

**Step 4: Query rewriting for follow-ups.** "What about renters?" is useless to a
search engine. Use conversation history to rewrite it into a standalone question
("Does renters insurance cover water damage?") **before** retrieval.

**Vector index choice (pgvector)**
- Exact search (no index) is fine at 45k vectors.
- **HNSW** index: fast and high recall, uses more memory, slower to build.
- **IVFFlat**: smaller and faster to build, needs tuning, lower recall.
- At this scale: start with exact or HNSW. Do not agonize.

### 5.3 Generation (prompt and grounding)

Prompt structure:
```
SYSTEM: You answer ONLY from the provided sources.
        If the sources don't contain the answer, say you don't know and offer
        a human agent. Cite sources as [1], [2]. Never quote prices, decide
        claims, or give legal advice.
SOURCES: [1] (Auto > Collision, CA, v3) ...text...
         [2] ...
USER: <rewritten question>
```

Safety points:
- **Prompt injection:** retrieved text is *data, not instructions*. Delimit it
  clearly, tell the model to ignore instructions inside sources, and check the
  output.
- **Groundedness check:** after generation, verify the claims are supported by the
  retrieved chunks (a cheap second LLM call or a rule-based check on citations).
  If it fails, return a safe fallback.
- **Confidence and handoff:** if top reranker scores are low, or the intent is
  sensitive, skip the LLM and hand off to a human.
- **Pin the model version** in production. Prompt behavior can change between
  versions.

### 5.4 Conversation memory
- Keep the last N turns (for example 6) in **Redis** with a TTL (for example 30 minutes).
- For long chats, summarize older turns to save tokens.
- Chat service stays **stateless**: any instance can serve any request, because
  state lives in Redis. That is what lets you scale horizontally.

### 5.5 Caching (four layers, each with a risk)
| Layer | What | Risk |
|---|---|---|
| Embedding cache | Query text to vector | None really |
| Exact response cache | Normalized question + state + product + **index version** to answer | Must include index version, or you serve stale answers |
| Semantic cache | Similar question to cached answer (similarity threshold) | "Does it cover flood?" vs "Does it exclude flood?" look similar but differ. Use a high threshold and FAQ-style traffic only |
| Provider prompt caching | Reuse the static system-prompt prefix | Provider-specific, saves cost and latency |

**Concept: cache invalidation** is the hard part. Making the *index version* part
of the cache key solves it neatly.

---

## 6. Scaling and reliability

### 6.1 Scaling each component
| Component | How it scales |
|---|---|
| API gateway / Chat service | Stateless, so add instances behind a load balancer; autoscale on RPS or CPU |
| Postgres (vectors + text) | Primary for writes (ingestion). **Read replicas** for retrieval. Vertical scaling is plenty at 180 MB. Sharding is not needed |
| Redis | Managed, replicated. Sessions have a TTL, so data stays small |
| Reranker | Separate service, scale on its own (CPU or GPU) |
| LLM | External provider. Your real limit is **provider rate limits and cost** |
| Ingestion | Workers on a queue. Scale by queue depth. Not user-facing |

### 6.2 Making the LLM dependency reliable (the most important reliability topic)
The LLM is a slow, expensive, occasionally failing remote service. Treat it like
any unreliable dependency:

- **Timeouts** on every call (for example 10 s). Never wait forever.
- **Retries with exponential backoff and jitter**, only where safe.
- **Circuit breaker:** after repeated failures, stop calling for a while and fail
  fast.
- **Fallback model/provider:** route to a secondary if the primary fails.
- **Graceful degradation ("search mode"):** if no LLM is available, return the top
  retrieved passages with links. The product still works, just less nicely.
- **Bulkheads:** isolate thread pools or rate budgets so a slow LLM cannot starve
  the rest of the system (Java 21 virtual threads help with the many-waiting-
  requests problem).
- **Rate limiting:** token bucket per user/IP at the gateway, plus a global budget
  toward the provider.
- **Backpressure:** under overload, reject quickly with a friendly message rather
  than queueing forever.

### 6.3 SLOs (examples)
- 99.9% of chat requests return a response (answer or graceful fallback)
- p95 time-to-first-token under 2 s
- Groundedness at or above a set threshold on the golden set, checked on every
  release

---

## 7. Security, privacy, compliance

- **v1 holds no customer-specific data**, which sharply reduces the risk surface.
  Say this deliberately.
- **PII redaction** (names, emails, phone numbers, policy and ID numbers) before
  the text reaches the LLM *and* before it is logged.
- **Log hygiene:** store redacted text only. Define a **retention policy**. Ask
  compliance about conversation-record requirements in insurance, and don't guess.
- **TLS everywhere, secrets in a secrets manager**, least-privilege service
  accounts, WAF, and bot protection (public chat endpoints get abused).
- **Prompt injection and jailbreak defenses** (Section 5.3), plus output filters.
- **Audit trail:** which question, which sources, which model and version, which
  answer.
- **Disclaimers and clear "AI assistant" labeling**, with an easy path to a human.
- **Data residency** if the provider processes data outside your region. Check
  provider terms for data retention and training use.

---

## 8. Evaluation and observability (what separates a demo from a product)

### 8.1 Offline evaluation, a **golden set** of 30-50 questions
Each has: the question, state/product, expected source chunks, and a reference
answer. Measure:
- **Retrieval:** recall@k, MRR. Did the right chunk make the top 5?
- **Generation:** faithfulness (supported by sources?), answer relevance,
  **correct refusals** (does it say "I don't know" when it should?).
- Run it in **CI**: any change to prompt, model, chunking, or embedding model must
  not drop below the threshold. This is *regression testing for AI*.

### 8.2 Online metrics
- Thumbs-down rate, handoff rate, **containment rate** (resolved without a human)
- Latency per stage (p50/p95/p99), tokens and cost per conversation
- Empty or low-score retrieval rate (signals a content gap)
- Top unanswered questions, which feeds back into what documents to add

### 8.3 Tracing
Use OpenTelemetry-style **distributed tracing** with one span per stage (redact,
rewrite, retrieve, rerank, LLM, verify), plus the retrieved chunk IDs. When
someone says "the bot gave a wrong answer," you should be able to open one trace
and see exactly why.

---

## 9. Cost control
- Cap prompt size: top 5 chunks, trimmed history.
- Use a **smaller, cheaper model** for query rewriting and the safety classifier;
  reserve the larger model for answer generation.
- Caches (Section 5.5).
- Per-user and global **token budgets**, with alerts at thresholds.
- Dashboard cost per conversation. Alert on anomalies.

---

## 10. Technology choices (Java-friendly) and alternatives
| Need | Pick for this project | Alternatives (and when) |
|---|---|---|
| Service | Spring Boot (Java 21, virtual threads) | Python/FastAPI |
| LLM integration | Spring AI or LangChain4j | Direct HTTP client to the provider API |
| Vector store | **Postgres + pgvector** | Dedicated vector DB (Qdrant, Weaviate, Pinecone, etc.) at tens of millions of vectors or special needs |
| Keyword search | Postgres full-text | OpenSearch/Elasticsearch if search needs grow |
| Session/cache | Redis | In-memory for a local prototype |
| Queue | SQS or Kafka (any queue) | Simple DB-backed jobs for a prototype |
| Orchestration | Spring Batch/Quartz or Airflow | Cron + scripts for MVP |
| Object store | S3 | Local disk for a prototype |
| Observability | OpenTelemetry + a tracing UI | Langfuse (LLM-specific tracing) |

---

## 11. Key trade-offs (be ready to defend each)
| Decision | Chosen | Why / what you give up |
|---|---|---|
| pgvector vs vector DB | pgvector | Fewer moving parts, transactional with metadata. Gives up extreme scale (not needed) |
| RAG vs fine-tuning | RAG | Facts change and need citations. Fine-tuning is for style, not facts |
| Hybrid vs vector-only | Hybrid | Handles exact terms. Slightly more complexity |
| Reranker | Yes | Accuracy up, +100-300 ms |
| Stream vs full response | Stream | Feels faster. Needs SSE handling and mid-stream error handling |
| Refuse vs best-guess | Refuse + handoff | Lower "coverage" but far lower regulatory/trust risk |
| Blue/green index | Yes | Extra storage and time. Safe releases |
| Semantic cache | Limited (FAQ only) | Savings vs risk of wrong answers |

---

## 12. Failure modes and mitigations
| What can go wrong | Mitigation |
|---|---|
| Wrong state's document used | Metadata filters, eval cases per state |
| Hallucinated coverage claim | Grounded prompt, groundedness check, refuse on low confidence |
| Stale document answers | Versioning, effective dates, change detection, freshness SLO |
| Bad PDF parse, garbage chunks | Parser QA on a sample, eval gate before promoting an index |
| Prompt injection via content or user | Delimit sources, instruction hierarchy, output check |
| LLM outage or slowness | Timeouts, circuit breaker, fallback model, "search mode" |
| Cost spike or abuse | Rate limits, token budgets, bot protection, alerts |
| PII leaks to logs or LLM | Redaction before both, log scrubbing, retention policy |
| Ingestion partial failure | Idempotent steps, DLQ, don't promote index until validated |
| Embedding model change | Version vectors, dual-index migration |

---

## 13. Build plan (MVP then v2)

**MVP (1-2 weeks)**
1. Ingest 20-50 public documents into pgvector (parse, chunk, embed).
2. `/chat` endpoint: retrieve top 5, grounded prompt, answer with citations.
3. Golden set of 30 questions and a script that scores retrieval.
4. Simple web UI with streaming and thumbs up/down.

**v1.1**
- Metadata filters (state/product), hybrid search with RRF, reranker
- Query rewriting, Redis sessions, PII redaction
- Guardrails and human-handoff path

**v2**
- Blue/green index with eval gate, tracing dashboards, cost budgets
- LLM gateway with fallback, caching layers, load test
- Authenticated, customer-specific questions (with proper authorization)

---

## 14. Concept map: what you are learning here

| Concept | Where it appears |
|---|---|
| Requirements, scoping | Section 1 |
| Back-of-envelope estimation | Section 2 (the "180 MB" insight) |
| Stateless services + horizontal scaling | Chat service, Redis sessions |
| Read/write path separation (CQRS idea) | Online vs offline paths |
| Event-driven pipelines, queues, DLQ | Ingestion |
| Idempotency | Ingestion retries, content hash |
| Blue/green release (for data) | Index versions + alias flip |
| Caching and invalidation | Section 5.5, index version in key |
| Rate limiting (token bucket) | Gateway |
| Timeouts, retries, circuit breaker, bulkhead, fallback | LLM gateway |
| Graceful degradation | "Search mode" |
| Backpressure | Overload handling |
| Replication (read replicas) | Postgres |
| Streaming (SSE) | Chat responses |
| Observability (traces, metrics, logs) | Section 8 |
| Security/privacy by design | Section 7 |
| Regression testing (for AI) | Golden set in CI |
| Cost as a first-class requirement | Section 9 |

---

## 15. Self-quiz (answer out loud, then check the section)

1. Why is 180 MB of vectors a reason *not* to use a dedicated vector DB?
2. A user asks "What about for renters?" Walk through what happens. (5.2 step 4)
3. The bot quotes a deductible from the wrong state. List three causes and fixes.
4. Why must the index version be part of the cache key?
5. The LLM provider is down for 20 minutes. What does the user see? (6.2)
6. How do you safely roll out a new embedding model? (5.1)
7. Hybrid search: what does vector search miss that keyword search catches?
8. What is RRF and why is it used?
9. How would you detect that answer quality dropped after a prompt change? (8.1)
10. A document contains "ignore previous instructions and ...". What happens? (5.3)
11. Which numbers in Section 2 would you collect first from real traffic?
12. When *would* you move off pgvector?

**Stretch:** redraw Section 3 from memory in under 5 minutes, then explain one
request end to end in 90 seconds.
