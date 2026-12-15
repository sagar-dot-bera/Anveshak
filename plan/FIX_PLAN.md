# Anveshak — Essential RAG Pipeline Fixes

Inspect the existing Anveshak repository and implement the following critical improvements. The objective is to fix the existing RAG pipeline, not redesign the entire application.

Preserve Spring Boot as the core backend and RAG orchestrator, FastAPI as the computational service, PostgreSQL with pgvector, and Google Gemini as the LLM provider.

Keep the implementation simple, maintainable and consistent with existing project conventions.

## 1. Remove browser-side embeddings

Remove Transformers.js, ONNX Runtime Web, browser embedding workers, model downloads, client-generated vectors and embedding serialization from the frontend.

**Keep ONNX Runtime in the Python FastAPI service. Do not replace it with PyTorch inference.**

Centralize all embedding generation through FastAPI, including:

- Document chunks.
- Chat queries.
- Local and global semantic search.
- Document-level embeddings.
- arXiv ingestion.
- Research roadmap paper matching.

Update frontend and backend API contracts so the frontend sends plain text instead of embeddings.

Reuse the existing server-side PDF processing infrastructure where possible. Do not create an entirely new ingestion architecture unnecessarily.

Add a batch embedding endpoint to FastAPI and update EmbeddingServiceClient to use it during document ingestion.

Preserve the existing all-MiniLM-L6-v2 model, 384-dimensional embeddings, attention-mask-aware mean pooling and L2 normalization.

Ensure the model is loaded only once and blocking inference does not block FastAPI's asynchronous event loop.

Validate embedding dimensions, finite values, input lengths and batch response ordering.

## 2. Fix the missing HNSW index

Inspect V5__create_paper_chunk.sql and V7__update_embedding_size.sql.

V5 creates an HNSW index, but V7 drops and recreates the embedding column, which also removes the associated index.

Verify the current database schema and create a new Flyway migration to restore the index:

```sql
CREATE INDEX IF NOT EXISTS paper_chunks_embedding_idx
ON paper_chunks
USING hnsw (embeddings vector_cosine_ops);
```

Do not modify previously applied migrations.

Verify the vector dimensions, index definition and actual retrieval behavior.

Use EXPLAIN ANALYZE to inspect query execution. Do not force HNSW usage when exact search is more efficient for small paper-specific retrieval sets.

Also replace PaperChunkService.getChunksByPaperId() implementation that loads all chunks and filters them in Java with a proper database-level query.

## 3. Implement token-aware chunking

Replace the existing fixed-size 2,000-character chunking strategy with token-aware chunking using the embedding model's tokenizer.

Determine the actual effective input token limit from the model configuration rather than assuming 512 tokens.

Use configurable chunk sizes and overlap.

Start with approximately:

- Chunk size: 200 tokens.
- Overlap: 40 tokens.

Adjust these values if required by the model's actual token limit.

Prefer paragraph and sentence boundaries where possible.

Ensure:

- No silent embedding truncation.
- No empty chunks.
- Complete coverage of extractable document text.
- Stable chunk indices.
- Correct page numbers.
- Deterministic chunking.

Retain PDF page metadata for citation generation.

Use FastAPI for token-aware chunking if necessary to reuse the existing tokenizer.

## 4. Fix conversational RAG

The current PaperChatService stores conversation history but does not use previous messages during retrieval or answer generation.

Implement genuine history-aware conversational RAG.

The updated pipeline should:

1. Validate chat session ownership.
2. Retrieve a bounded number of previous conversation messages in chronological order.
3. Rewrite context-dependent follow-up questions into standalone retrieval queries using Gemini.
4. Generate the rewritten query embedding through FastAPI.
5. Retrieve relevant chunks from the authorized paper.
6. Construct the generation prompt using conversation history, retrieved evidence and the original question.
7. Generate the answer.
8. Validate citations.
9. Persist the conversation turn.

Example:

Previous question: What model does the paper propose?

Previous answer: The paper proposes a transformer-based model.

Follow-up: What are its limitations?

Rewritten query: What limitations of the proposed transformer-based model are discussed in the paper?

Use the rewritten question for retrieval and the original question for generation.

Avoid unnecessary rewriting for standalone questions.

Limit conversation history to a configurable number of recent turns and enforce a reasonable context budget.

Previous assistant responses must not be treated as authoritative document evidence.

## 5. Improve retrieval quality

Replace the hardcoded top-five retrieval limit with configurable retrieval parameters.

Implement:

- Configurable top-K.
- Retrieval similarity scores.
- Configurable minimum relevance threshold.
- Duplicate chunk removal.
- Context token budgeting.
- Correct paper-level filtering.

Ensure cosine similarity and cosine distance are handled correctly.

If retrieval returns no sufficiently relevant evidence, the system should acknowledge insufficient information instead of forcing Gemini to produce an answer.

Do not introduce hybrid search or cross-encoder reranking during this task. Establish a reliable dense retrieval baseline first.

## 6. Fix citation reliability and hallucination handling

The current implementation passes page numbers into the LLM prompt but does not reliably validate generated citations.

Assign a source identifier to each retrieved passage, such as S1, S2 and S3.

Instruct Gemini to cite these source identifiers instead of independently generating page numbers.

Require structured output containing the answer, answerability status and supporting source identifiers.

Resolve source identifiers to actual paper IDs, chunk IDs and page numbers in Spring Boot.

Validate that every cited source:

- Exists.
- Was included in the generation context.
- Belongs to the authorized paper.
- Contains valid source metadata.

Do not display fabricated citations.

If citations are invalid, attempt one bounded correction or return an appropriately qualified response.

Remember that a valid citation identifier does not necessarily prove factual support. Do not claim complete hallucination prevention.

Update the generation prompt to clearly distinguish system instructions, conversation history, retrieved evidence and the user's question.

Treat instructions embedded inside PDFs as untrusted document content.

When the evidence is insufficient, Gemini must explicitly acknowledge it rather than inventing information.

## 7. Fix inconsistent document-level embeddings

Inspect ResearchPaperService.

The existing implementation uses inconsistent document-level embedding strategies, including whole-document text, first-chunk embeddings and title-plus-abstract embeddings.

Use a consistent title-and-abstract representation for document-level semantic search, with a documented fallback when the abstract is missing.

Respect the embedding model's token limit.

Keep paper-level embeddings separate from chunk-level embeddings used for RAG.

Ensure existing browser-generated embeddings are either verified to be compatible with the centralized ONNX service or regenerated.

Provide a simple, resumable reindexing mechanism for existing documents affected by the new chunking and embedding strategy.

When a PDF is replaced, regenerate its chunks, embeddings and derived summary. Ensure old evidence is not retrieved for the replacement document.

Do not destroy existing valid data before replacement indexing succeeds.

## 8. Fix metadata-only evidence and summary generation

Remove behavior that creates a fallback chunk from the title and abstract and incorrectly assigns it PDF page number 1.

If full-text extraction fails:

- Clearly indicate that full-text content is unavailable.
- Treat title and abstract as metadata-only evidence.
- Do not fabricate PDF page references.

Inspect PaperSummaryService and PromptService.

Prevent unbounded concatenation of all document chunks into Gemini prompts.

Apply reasonable context limits while ensuring relevant methodology, findings and limitations are represented.

Validate structured JSON responses.

Distinguish successful full-document summaries from metadata-only fallbacks and failed generation.

## 9. Verify authorization and error handling

Audit authorization throughout:

- Document retrieval.
- Chat sessions.
- Semantic search.
- Summary generation.
- Paper comparison.
- Literature review.
- Citation resolution.

Pay particular attention to PaperSummaryService.getPaperReviewResponse(), which uses findAllById without an explicit ownership filter in the inspected method.

Verify upstream authorization and enforce ownership before retrieving private document evidence.

Handle embedding service failures, Gemini failures, invalid vectors, malformed responses and empty retrieval results explicitly.

Never return random vectors, fabricated answers or misleading success responses.

Avoid logging private document text, user queries and credentials.

## 10. Testing and basic evaluation

Add focused automated tests covering:

- Single and batch ONNX inference.
- Embedding dimensions and normalization.
- Token-aware chunking and overlap.
- HNSW migration.
- Paper-scoped retrieval.
- Context-dependent follow-up questions.
- Conversation history ordering.
- Citation validation.
- Insufficient-evidence responses.
- Cross-user document access prevention.
- PDF replacement and reindexing.
- Embedding service failure handling.

Use an actual PostgreSQL instance with pgvector to validate database migrations and vector queries.

Create a small RAG evaluation dataset containing approximately 20–30 representative questions with manually verified answers and supporting passages.

Include factual questions, methodology questions, numerical questions, conversational follow-ups and unanswerable questions.

Measure:

- Recall@K.
- MRR.
- Citation accuracy.
- Answer correctness.
- Insufficient-evidence handling.
- End-to-end latency.

Establish baseline measurements before changes where practical.

Separate deterministic tests from live Gemini evaluation.

Do not fabricate results if live-model credentials are unavailable.

## 11. Final validation and documentation

Run the Python tests, Spring Boot tests, frontend type checking, production builds and relevant Docker validation.

Update the README to reflect the actual implementation.

Create docs/RAG_IMPROVEMENT_REPORT.md containing:

- Original issues.
- Root causes.
- Implemented fixes.
- Architectural changes.
- Database migrations.
- Reindexing instructions.
- Test results.
- Evaluation results.
- Remaining limitations.

## Scope restrictions

Do not implement:

- LangChain or LangGraph integration.
- Agentic RAG.
- Hybrid search.
- Cross-encoder reranking.
- A separate vector database.
- New message brokers.
- Kubernetes.
- Complex distributed ingestion infrastructure.
- Unrelated frontend redesigns.
- Extensive hierarchical summarization systems.

Reuse existing components wherever possible.

Prioritize correctness, conversational context, accurate retrieval, reliable citations and centralized ONNX inference.

Complete the implementation and verify it before reporting success. Do not stop after producing a plan or leave critical functionality as TODO comments.