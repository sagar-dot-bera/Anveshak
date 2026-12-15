# Anveshak

Anveshak is a workspace for reading and organizing research papers. Ask a follow-up question about a PDF, open the cited page, or search your library and the arXiv index in plain language.

- **Read and chat:** Upload a PDF or import an arXiv paper. Ask questions about that paper and jump from a verified source to its PDF page.
- **Search:** Find papers by meaning across your library or the global arXiv index.
- **Review:** Read structured summaries, compare papers side by side, and collect summaries of selected papers for a literature review.
- **Organize and learn:** Group papers into collections and generate topic roadmaps with related arXiv readings.

## Quick start

Use Docker with the Compose plugin to run the full stack. You will also need a Supabase Storage project and a Gemini API key. The first embedding image build downloads the pinned MiniLM model; the running embedding service does not need to download it again.

### 1. Configure the environment

On a fresh checkout, copy [`.env.example`](.env.example) to `.env` in the repository root. Set the database, Gemini, Supabase, and authentication values before starting the containers.

| Configuration | What to set |
| --- | --- |
| PostgreSQL | Set `POSTGRES_DB`, `POSTGRES_USER`, and `POSTGRES_PASSWORD`. For the bundled database, use `SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/anveshak_db` inside Compose (substitute your database name), and match the Spring username and password to the PostgreSQL values. |
| Embeddings | Set `EMBEDDING_SERVICE_URL=http://embedding:8001` for the containerized backend. |
| Gemini | Set `GEMINI_API_KEY`. Set `GEMINI_MODEL` if your deployment uses a different model. |
| PDF storage | Create a private Supabase bucket. Set `SUPABASE_URL`, `SUPABASE_BUCKET_NAME`, and the Supabase credentials in the template. The backend's PDF storage client uses `SUPABASE_SERVICE_ROLE_KEY`; do not expose it to the frontend. |
| Authentication | Set `JWT_PRIVATE_KEY` and `JWT_PUBLIC_KEY` to the RSA key contents, not file paths. The backend accepts the Base64 bodies of a PKCS#8 private key and an X.509 public key on single lines. Configure mail settings for email verification and password recovery. For Google sign-in, set `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`, and `APP_GOOGLE_CLIENT_ID`; register `http://localhost:8080/api/auth/google/callback` for the redirect flow. |
| Browser | Use `APP_API_BASE_URL=http://localhost:8080` and `FRONTEND_URL=http://localhost:5173` locally. The browser uses the host URL, not a Compose service name. |

### 2. Start the app

Run from the repository root:

```sh
docker compose up --build -d
docker compose ps
```

| Service | Local address |
| --- | --- |
| Web app | [http://localhost:5173](http://localhost:5173) |
| Spring Boot API | [http://localhost:8080/health](http://localhost:8080/health) |
| FastAPI embedding service | [http://127.0.0.1:8001/health](http://127.0.0.1:8001/health) |
| PostgreSQL | `localhost:5436` |

Flyway applies database migrations when the backend starts. The global arXiv index is empty until records are imported by the harvester. To trigger a harvest, configure `ADMIN_HARVEST_TOKEN` and send it as the `X-Admin-Token` header to `POST /api/admin/harvest/arxiv`. The endpoint is disabled when the token is unset.

## How paper chat works

```mermaid
flowchart LR
    Browser["React: PDFs and plain text"] --> API["Spring Boot: auth, indexing, retrieval"]
    API --> Encoder["FastAPI: MiniLM tokenizer and ONNX Runtime"]
    API --> DB["PostgreSQL + pgvector"]
    API --> Storage["Supabase: PDF objects"]
    API --> Gemini["Gemini: query rewriting and generation"]
```

1. **Index the PDF.** PDFBox extracts text page by page. FastAPI splits it into token-aware passages, using 200 payload tokens and 40 tokens of overlap by default. It batches the passages through the server-side `all-MiniLM-L6-v2` ONNX model and returns 384-dimensional, L2-normalized vectors. Passage vectors retain page and chunk positions. Separate paper-level search vectors use the title and the abstract prefix that fits, or the title alone when no abstract is available.
2. **Retrieve evidence.** Spring checks paper and chat-session ownership. For likely follow-ups it uses recent conversation to rewrite the retrieval query, then ranks passages from that paper by cosine similarity. The default is up to eight passages with a minimum similarity of 0.25, subject to deduplication and a context budget. [Flyway V10](backend/src/main/resources/db/migration/V10__restore_rag_indexes.sql) restores the chunk HNSW index; paper chat still ranks its paper-local candidates exactly.
3. **Answer and cite.** Gemini answers the original question from the selected passages. Conversation history helps resolve references but is not evidence for factual claims. Spring checks the returned source IDs before attaching actual PDF page numbers. If evidence is insufficient or source IDs cannot be verified, chat says so rather than supplying a page reference.

Scanned or otherwise unextractable PDFs have no citable passages; OCR is not included. Summaries use selected excerpts, not every page. A validated citation links to supplied evidence but does not prove every claim in an AI-generated answer.

## Reindex papers from an older version

After upgrading, open **My Library** and choose **Reindex** on flagged papers. The API equivalent is an authenticated `POST /papers/{paperId}/reindex`. For multiple papers, list them with `GET /papers` and process entries with `reindexRequired: true` one at a time so an interrupted run can resume. Legacy vectors and chunks stay stored until rebuilt, but they are not used for local semantic search or new PDF citations.

## API

See the [OpenAPI description](backend/src/main/resources/openapi.yml). Paper and chat requests require an access token in the `Authorization: Bearer <token>` header.

| Method and path | Purpose |
| --- | --- |
| `GET /papers` | List the current user's papers and reindex status. |
| `POST /papers` | Upload a multipart request with a JSON `paper` part and a `pdfFile` part. |
| `POST /papers/import` | Import a paper from arXiv. |
| `GET /papers/{paperId}/pdf` | Download the authorized PDF. |
| `POST /papers/search/local` | Search the user's indexed papers with a JSON `query`. |
| `POST /papers/search/global` | Search the arXiv index with a JSON `query` and `limit`. |
| `POST /chat-sessions` | Open a chat for a paper using its `paperId`. |
| `GET /chat-sessions/{sessionId}/messages` | Read conversation history and verified sources. |
| `POST /chat-sessions/{sessionId}/messages` | Submit `{"message":"What did the authors find?"}`. |

## Development and validation

- [`frontend/`](frontend) — React 19, TypeScript, Vite, and PDF.js. Use Node.js 22.13+; run `npm ci`, then `npm run dev` or `npm run build`. For host-run Vite, put the public `APP_API_BASE_URL` and `APP_GOOGLE_CLIENT_ID` settings in `frontend/.env.local`.
- [`backend/`](backend) — Java 21, Spring Boot 4.1, Maven, and Flyway. Run `./mvnw verify` from that directory (or `mvnw.cmd verify` on Windows). If you run Spring on the host, set its environment before launch and use `jdbc:postgresql://localhost:5436/anveshak_db` and `http://localhost:8001` for the containerized dependencies.
- [`embeddingService/`](embeddingService) — FastAPI, Python 3.11 in Docker, and ONNX Runtime CPU. The pinned model's tokenizer is shared by chunking and inference; the frontend does not generate embeddings.

The [RAG improvement report](docs/RAG_IMPROVEMENT_REPORT.md) covers configuration, PDF replacement, pgvector integration tests, and the [24-question evaluation dataset](docs/rag_eval/cedar.json). Retrieval was benchmarked against the real encoder; live Gemini answer quality was not measured.

## License and attribution

All rights reserved. Designed and developed by Sagar Bera and contributors.
