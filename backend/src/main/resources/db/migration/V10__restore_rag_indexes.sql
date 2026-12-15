CREATE INDEX IF NOT EXISTS paper_chunks_embedding_idx
ON paper_chunks USING hnsw (embeddings vector_cosine_ops);

ALTER TABLE research_papers ADD COLUMN rag_index_version integer NOT NULL DEFAULT 0;
ALTER TABLE research_papers ADD COLUMN full_text_available boolean;

ALTER TABLE paper_summaries ADD COLUMN status varchar(24) NOT NULL DEFAULT 'LEGACY';
ALTER TABLE chat_messages ADD COLUMN citations jsonb;
ALTER TABLE chat_messages ADD COLUMN answer_status varchar(24);
CREATE INDEX chat_messages_session_recent_idx ON chat_messages (session_id, created_at DESC, id DESC);
