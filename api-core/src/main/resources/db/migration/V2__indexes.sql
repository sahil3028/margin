CREATE INDEX IF NOT EXISTS idx_repo_memberships_user_id
    ON repo_memberships (user_id, repo_id);

CREATE INDEX IF NOT EXISTS idx_messages_thread_cursor
    ON messages (thread_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_threads_repo_inbox
    ON threads (repo_id, last_message_at DESC);

CREATE INDEX IF NOT EXISTS idx_refresh_tokens_active_family
    ON refresh_tokens (family_id)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_repo_documents_repo_visibility
    ON repo_documents (repo_id, visibility, ingestion_status);

CREATE INDEX IF NOT EXISTS idx_document_chunks_repo_vis
    ON document_chunks (repo_id, visibility);

CREATE INDEX IF NOT EXISTS idx_document_chunks_embedding_hnsw
    ON document_chunks USING hnsw (embedding halfvec_cosine_ops)
    WITH (m = 16, ef_construction = 64);

CREATE INDEX IF NOT EXISTS idx_document_chunks_search_gin
    ON document_chunks USING gin (search_vector);

CREATE INDEX IF NOT EXISTS idx_idempotency_keys_expires
    ON idempotency_keys (expires_at);

