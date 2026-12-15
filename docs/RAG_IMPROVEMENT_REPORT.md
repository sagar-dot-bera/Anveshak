# Anveshak RAG improvement report

## Root causes and fixes

| Original issue | Fix |
|---|---|
| The browser downloaded a separate quantized MiniLM export and supplied vectors, including vectors that became authoritative PDF evidence. | The browser now sends PDFs and plain text. Spring uses FastAPI for page chunking, batch embedding, document embeddings and queries. It no longer accepts browser vectors or browser-supplied evidence. PDF.js remains for viewing. |
| V5 created an HNSW index on the chunk vector column; V7 dropped that column, implicitly dropping its index. Paper-scoped chunk reads also loaded unrelated rows. | V10 restores the cosine HNSW index on `vector(384)`. Paper lookups and candidate ranking are scoped in SQL. Chat uses exact cosine ranking within the authorized paper, retaining full recall within that set instead of filtering a global ANN result after the fact. |
| Character windows and silent tokenizer truncation could skip parts of a PDF. Page-local indices and page-1 metadata fallbacks created unreliable citations. | PDFBox retains page boundaries. The tokenizer fits complete windows to the SentenceTransformers limit (256 tokens including two special tokens), with 200 payload tokens and 40 overlap by default. Chunk indices are document-wide. Empty/scanned PDFs do not produce fake chunks. |
| Chat ignored stored history, hardcoded five candidates and trusted AI-generated page references. | Spring checks both session and paper ownership, takes bounded recent history in chronological order and asks Gemini to rewrite probable follow-ups. It embeds the rewrite but answers the original question. Ranked, deduplicated evidence must fit the threshold and context budget. JSON source IDs resolve to actual chunk and page IDs. Invalid model citations get one correction, then a qualified abstention. |
| Paper embeddings were whole-text, first-chunk, or metadata vectors depending on the entry point. Replacing a PDF did not refresh derived evidence. | The document representation is title plus the fitting abstract prefix (title only if absent), stored separately from passage vectors. Upload, import, replacement and reindex share the same ingestion path. Replacement stages embeddings before committing, rolls back on full-text summary failure and invalidates historical page links to removed chunks. |
| Summary prompts concatenated everything, fallback summaries looked successful, and literature review fetched papers by ID after merely authenticating the caller. | Summaries sample across the PDF and prioritize methodology, findings, and limitations under a context budget. JSON fields are checked for presence, type and size. Results distinguish `FULL_TEXT`, `METADATA_ONLY`, `FAILED`, and legacy reindex requirements. Review and comparison authorize the entire selection before loading summaries. |

## Architecture and operation

Spring Boot remains the orchestrator. FastAPI loads the pinned publisher export of `all-MiniLM-L6-v2` once per process, runs ONNX Runtime CPU inference off the async event loop, and uses attention-mask-weighted mean pooling followed by L2 normalization. Spring verifies dimension, finiteness, normalization, batch cardinality and positional indices. Oversized queries are rejected, not truncated. The document representation deliberately clips the abstract prefix to fit. Neither service fabricates vectors on errors.

The backend owns storage keys and uses unique object keys for new PDFs. A failed replacement removes the staged object on rollback; the previous object is retired only after a durable commit. Legacy filename keys are not automatically deleted because they may be shared. A legacy key referenced by different owners is treated as ambiguous: the owner must replace it with the original PDF. Imports accept validated arXiv PDF identifiers/URLs (or the operator-configured HTTPS source), not arbitrary destinations.

Default settings:

| Setting | Default |
|---|---:|
| `RAG_CHUNK_TOKENS` / `RAG_CHUNK_OVERLAP` | 200 / 40 |
| `rag.top-k` / `rag.min-similarity` | 8 / 0.25 |
| `rag.history-turns` | 6 |
| `rag.history-budget` / `rag.evidence-budget` | 3,000 / 10,000 |
| Summary evidence budget | 16,000 |

Budgets charge one estimated token per UTF-8 byte, including evidence labels and JSON escaping, to stay conservative without extra model calls. They are not Gemini token-count measurements. Set Spring properties in application configuration or use the environment examples in [the sample environment file](../.env.example). The Python service reports its effective model limit at `/health`. Change chunk settings before reindexing documents, and use the same model for stored and query vectors.

## Database migration and retrieval

[V10](../backend/src/main/resources/db/migration/V10__restore_rag_indexes.sql) adds the restored `paper_chunks_embedding_idx` (`hnsw`, `vector_cosine_ops`), per-paper index/full-text status, summary status, and persisted chat citation metadata. V1–V9 were not changed. Flyway applied all ten migrations against a disposable PostgreSQL 17.12 instance with pgvector and Hibernate validated the schema. The integration test checks `vector(384)`, the index definition, and checks that an equally close chunk in a different paper is excluded.

For the seeded two-passage target, `EXPLAIN (ANALYZE, BUFFERS)` selected the target with a bitmap scan on `paper_chunks_paper_idx`, ran a cosine filter, then sorted the paper's results exactly. It returned one result and filtered one below threshold (about 0.04–0.06 ms in validation runs). The planner was not configured to force HNSW. Chat intentionally uses a materialized paper-local set to avoid post-filter ANN misses.

## Reindexing and replacement

1. Start PostgreSQL, FastAPI and the updated backend and frontend. Let Flyway apply V10. Do not drop old chunks or regenerate vectors in the browser.
2. Use **My Library → Reindex** on flagged papers. For many papers, call authenticated `GET /papers`, select entries with `reindexRequired: true`, and process each ID with `POST /papers/{paperId}/reindex`. Process one paper at a time with the owner's bearer token; re-list to resume. Completed papers are skipped on repeat calls. Legacy paper vectors and chunks are retained but excluded from local semantic search and new chat evidence until rebuilt.
3. `fullTextAvailable: false` means metadata only. `summaryStatus: FAILED` means indexing succeeded but summary generation did not; retry the same reindex endpoint after Gemini is available. PDFs with an ambiguous legacy storage key require a replacement rather than automatic reindexing.
4. To replace a PDF, submit multipart `PATCH /papers/{paperId}` with the JSON `paper` part (an empty object is allowed) and the new `pdfFile` part. Embedding or full-text summary failure leaves the prior document, chunks and summary active. Existing conversation text remains visible; history responses discard source links when the cited chunks were replaced.

Old arXiv vectors were already produced by the server with the same MiniLM model. They remain searchable; new harvests use the normalized title-and-abstract representation. This migration does not run a production backfill.

## Validation and evaluation

The automated suite uses deterministic Gemini responses to exercise history order and follow-ups, empty evidence, invalid and stale citations, authorization, PDF replacement and rollback, and failure propagation. The PostgreSQL suite exercises real Flyway, SQL and JPA. Its ONNX-enabled case tests PDF upload, retrieval and a persisted citation through the real FastAPI encoder and database while substituting only the answer provider and object storage.

Verified:

- **Python:** 7 tests passed with the real pinned ONNX model, including padding-aware pooling, ordered batching, 384 dimensions, normalization, length rejection, concurrent inference and deterministic overlap.
- **Spring:** 34 tests passed (including 5 pgvector/ONNX integration cases), no skips or failures. Maven produced the Spring Boot executable JAR.
- **Frontend:** TypeScript project build and Vite production bundle passed. Vite reported the existing large frontend bundle warning.
- **Containers:** Compose configuration validated; backend, frontend and ONNX images built. The benchmark and ONNX-client checks used a running container, and the final embedding image produced a 384-dimensional vector with networking disabled.

To reproduce: stage the model with `embeddingService/export_model.py` and the same `ONNX_CACHE_DIR`, then run `python -m unittest discover -s embeddingService -v`. For Spring, point `ANVESHAK_TEST_DB_URL`, `ANVESHAK_TEST_DB_USER`, and `ANVESHAK_TEST_DB_PASSWORD` at a **disposable** pgvector database and set `ANVESHAK_TEST_ENCODER_URL` to a running embedding service. Then run `mvn -f backend/pom.xml verify` (use a supported JVM timezone such as UTC if JDBC rejects the host timezone). Without the test DB URL, pgvector cases are skipped. For TypeScript and the production bundle, run `npm run build` under [frontend](../frontend).

The [Cedar dataset](rag_eval/cedar.json) contains 24 questions: 19 answerable (including four follow-ups) and five unanswerable. Expected answers were checked against the fixture's explicit supporting sentences; the runner checks that each gold passage is present on its specified page. `python docs/rag_eval/run.py --embedding http://localhost:8001` uses the real ONNX HTTP API and exact cosine scoring, without calling Gemini. The fixed-character baseline is a proxy using the same encoder, top-five, no threshold and raw questions; a historical live-model baseline was not available. The resolved-follow-up mode uses manually authored standalone queries, not measured Gemini rewriting.

| Retrieval mode | Recall@K | MRR | Unanswerable rejected at retrieval | Query embedding + ranking p50 / p95 |
|---|---:|---:|---:|---:|
| Fixed-character proxy, K=5, no threshold | 1.000 | 0.776 | 0/5 | 13.43 / 16.61 ms |
| Token-aware, K=8, raw questions, threshold 0.25 | 0.684 | 0.575 | 1/5 | 16.49 / 36.53 ms |
| Token-aware, K=8, manually resolved follow-ups, threshold 0.25 | 0.789 | 0.680 | 1/5 | 14.49 / 39.40 ms |

The ungated baseline retrieved almost the entire six-chunk corpus and did not abstain on any negative. The new fixture yields seven token-aware chunks; the score cutoff trades recall for rejecting weak candidates. Manually resolving follow-ups recovered two gold passages at the same cutoff. Earlier cutoff sweeps on the initial fixture showed that 0.35 was overly restrictive; 0.25 is a configurable starting point, not a general quality claim.

Live answer correctness, live citation accuracy, abstention and end-to-end latency are **not measured**: usable Gemini credentials were not available for verification. The deterministic citation tests establish ID and metadata validation, not factual entailment. To evaluate live, render each of the six dataset `pages` entries onto its own PDF page, upload as a test user, set `ANVESHAK_EVAL_TOKEN` in the environment, and run:

```sh
python docs/rag_eval/run.py --api http://localhost:8080 --paper <fixture-paper-id>
```

The live runner creates one session per case, replays prior context for follow-ups, and reports page-level citation precision, gold-page coverage, abstention and request latency. Review every answer against the stated support passage and pass a JSON map of case ID to human correctness decision with `--human-scores` to aggregate factual correctness. Page precision is not claim-level citation accuracy.

## Remaining limitations

- No OCR; raster-only or unextractable PDFs still need a text-layer PDF for citations.
- The global HNSW index is restored but not required by exact paper-local chat retrieval; larger paper-local sets warrant separate performance evaluation.
- A minimum similarity score cannot establish answerability. Several related but unanswerable questions passed retrieval; Gemini must still abstain based on the evidence.
- Source IDs and pages are validated, but neither citation entailment nor hallucination prevention is guaranteed. Existing legacy answer prose is marked unverified.
- Full-text summaries use bounded representative excerpts, not a guarantee that every detail or section was summarized. The fixture is a small smoke benchmark, not domain-wide calibration.
