CREATE TABLE thread_ai_reviews (
    thread_id UUID PRIMARY KEY REFERENCES threads(id) ON DELETE CASCADE,
    repo_id UUID NOT NULL REFERENCES repositories(id) ON DELETE CASCADE,
    status TEXT NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'READY', 'FAILED')),
    verdict TEXT CHECK (verdict IN ('CORRECT', 'WRONG')),
    short_note TEXT,
    sources_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    reviewed_message_id UUID,
    error_message TEXT,
    requested_by UUID NOT NULL REFERENCES users(id),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_thread_ai_reviews_repo_status
    ON thread_ai_reviews (repo_id, status);

ALTER TABLE thread_ai_reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE thread_ai_reviews FORCE ROW LEVEL SECURITY;

GRANT SELECT, INSERT, UPDATE, DELETE ON thread_ai_reviews TO margin_app;

CREATE POLICY thread_ai_reviews_reviewer_only ON thread_ai_reviews
    FOR ALL TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()))
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
