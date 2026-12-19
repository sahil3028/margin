CREATE OR REPLACE FUNCTION public.app_current_user_id()
RETURNS UUID
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    configured_user_id TEXT;
BEGIN
    configured_user_id := NULLIF(current_setting('app.current_user_id', true), '');
    IF configured_user_id IS NULL THEN
        RETURN NULL;
    END IF;
    RETURN configured_user_id::UUID;
EXCEPTION
    WHEN invalid_text_representation THEN
        RETURN NULL;
END;
$$;

CREATE OR REPLACE FUNCTION public.app_is_repo_reviewer(p_repo_id UUID, p_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.repo_memberships AS membership
        WHERE membership.repo_id = p_repo_id
          AND membership.user_id = p_user_id
          AND membership.role IN ('OWNER', 'REVIEWER')
    )
$$;

CREATE OR REPLACE FUNCTION public.app_is_repo_member(p_repo_id UUID, p_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.repo_memberships AS membership
        WHERE membership.repo_id = p_repo_id
          AND membership.user_id = p_user_id
    )
$$;

CREATE OR REPLACE FUNCTION public.app_repo_allows_rubric_hints(p_repo_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.repositories AS repository
        WHERE repository.id = p_repo_id
          AND repository.student_ai_mode IN ('SOCRATIC_HINTS', 'FULL_REVIEW')
    )
$$;

REVOKE ALL ON FUNCTION public.app_current_user_id() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_is_repo_reviewer(UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_is_repo_member(UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_repo_allows_rubric_hints(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.app_current_user_id() TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_is_repo_reviewer(UUID, UUID) TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_is_repo_member(UUID, UUID) TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_repo_allows_rubric_hints(UUID) TO margin_app;

ALTER TABLE users ENABLE ROW LEVEL SECURITY;
ALTER TABLE users FORCE ROW LEVEL SECURITY;
ALTER TABLE refresh_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE refresh_tokens FORCE ROW LEVEL SECURITY;
ALTER TABLE repositories ENABLE ROW LEVEL SECURITY;
ALTER TABLE repo_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE threads ENABLE ROW LEVEL SECURITY;
ALTER TABLE threads FORCE ROW LEVEL SECURITY;
ALTER TABLE messages ENABLE ROW LEVEL SECURITY;
ALTER TABLE messages FORCE ROW LEVEL SECURITY;
ALTER TABLE attachments ENABLE ROW LEVEL SECURITY;
ALTER TABLE attachments FORCE ROW LEVEL SECURITY;
ALTER TABLE repo_documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE repo_documents FORCE ROW LEVEL SECURITY;
ALTER TABLE document_chunks ENABLE ROW LEVEL SECURITY;
ALTER TABLE document_chunks FORCE ROW LEVEL SECURITY;
ALTER TABLE idempotency_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE idempotency_keys FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS users_select_self ON users;
CREATE POLICY users_select_self ON users
    FOR SELECT TO margin_app
    USING (id = app_current_user_id());
DROP POLICY IF EXISTS users_insert_self ON users;
CREATE POLICY users_insert_self ON users
    FOR INSERT TO margin_app
    WITH CHECK (id = app_current_user_id());
DROP POLICY IF EXISTS users_update_self ON users;
CREATE POLICY users_update_self ON users
    FOR UPDATE TO margin_app
    USING (id = app_current_user_id())
    WITH CHECK (id = app_current_user_id());

DROP POLICY IF EXISTS refresh_tokens_user_scope ON refresh_tokens;
CREATE POLICY refresh_tokens_user_scope ON refresh_tokens
    FOR ALL TO margin_app
    USING (user_id = app_current_user_id())
    WITH CHECK (user_id = app_current_user_id());

DROP POLICY IF EXISTS repositories_read_member ON repositories;
CREATE POLICY repositories_read_member ON repositories
    FOR SELECT TO margin_app
    USING (owner_id = app_current_user_id() OR app_is_repo_member(id, app_current_user_id()));
DROP POLICY IF EXISTS repositories_insert_owner ON repositories;
CREATE POLICY repositories_insert_owner ON repositories
    FOR INSERT TO margin_app
    WITH CHECK (owner_id = app_current_user_id());
DROP POLICY IF EXISTS repositories_update_reviewer ON repositories;
CREATE POLICY repositories_update_reviewer ON repositories
    FOR UPDATE TO margin_app
    USING (owner_id = app_current_user_id() OR app_is_repo_reviewer(id, app_current_user_id()))
    WITH CHECK (owner_id = app_current_user_id() OR app_is_repo_reviewer(id, app_current_user_id()));
DROP POLICY IF EXISTS repositories_delete_reviewer ON repositories;
CREATE POLICY repositories_delete_reviewer ON repositories
    FOR DELETE TO margin_app
    USING (owner_id = app_current_user_id() OR app_is_repo_reviewer(id, app_current_user_id()));

DROP POLICY IF EXISTS repo_memberships_read_self_or_reviewer ON repo_memberships;
CREATE POLICY repo_memberships_read_self_or_reviewer ON repo_memberships
    FOR SELECT TO margin_app
    USING (user_id = app_current_user_id() OR app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS repo_memberships_insert_reviewer_or_initial_owner ON repo_memberships;
CREATE POLICY repo_memberships_insert_reviewer_or_initial_owner ON repo_memberships
    FOR INSERT TO margin_app
    WITH CHECK (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            role = 'OWNER'
            AND user_id = app_current_user_id()
            AND EXISTS (
                SELECT 1 FROM public.repositories AS repository
                WHERE repository.id = repo_id AND repository.owner_id = app_current_user_id()
            )
        )
    );
DROP POLICY IF EXISTS repo_memberships_update_reviewer ON repo_memberships;
CREATE POLICY repo_memberships_update_reviewer ON repo_memberships
    FOR UPDATE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()))
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS repo_memberships_delete_reviewer ON repo_memberships;
CREATE POLICY repo_memberships_delete_reviewer ON repo_memberships
    FOR DELETE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()));

DROP POLICY IF EXISTS threads_select_member ON threads;
CREATE POLICY threads_select_member ON threads
    FOR SELECT TO margin_app
    USING (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (student_id = app_current_user_id() AND app_is_repo_member(repo_id, app_current_user_id()))
    );
DROP POLICY IF EXISTS threads_insert_student ON threads;
CREATE POLICY threads_insert_student ON threads
    FOR INSERT TO margin_app
    WITH CHECK (student_id = app_current_user_id() AND app_is_repo_member(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS threads_update_participant ON threads;
CREATE POLICY threads_update_participant ON threads
    FOR UPDATE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()) OR student_id = app_current_user_id())
    WITH CHECK (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (student_id = app_current_user_id() AND app_is_repo_member(repo_id, app_current_user_id()))
    );

DROP POLICY IF EXISTS messages_select_accessible_thread ON messages;
CREATE POLICY messages_select_accessible_thread ON messages
    FOR SELECT TO margin_app
    USING (
        EXISTS (
            SELECT 1
            FROM public.threads AS thread
            WHERE thread.id = messages.thread_id
              AND (
                  app_is_repo_reviewer(thread.repo_id, app_current_user_id())
                  OR (thread.student_id = app_current_user_id()
                      AND app_is_repo_member(thread.repo_id, app_current_user_id()))
              )
        )
        AND (sender_type <> 'AI_MENTOR_DRAFT' OR EXISTS (
            SELECT 1
            FROM public.threads AS thread
            WHERE thread.id = messages.thread_id
              AND app_is_repo_reviewer(thread.repo_id, app_current_user_id())
        ))
    );
DROP POLICY IF EXISTS messages_insert_accessible_thread ON messages;
CREATE POLICY messages_insert_accessible_thread ON messages
    FOR INSERT TO margin_app
    WITH CHECK (
        EXISTS (
            SELECT 1
            FROM public.threads AS thread
            WHERE thread.id = messages.thread_id
              AND (
                  app_is_repo_reviewer(thread.repo_id, app_current_user_id())
                  OR (thread.student_id = app_current_user_id()
                      AND app_is_repo_member(thread.repo_id, app_current_user_id()))
              )
        )
        AND (sender_type <> 'AI_MENTOR_DRAFT' OR EXISTS (
            SELECT 1
            FROM public.threads AS thread
            WHERE thread.id = messages.thread_id
              AND app_is_repo_reviewer(thread.repo_id, app_current_user_id())
        ))
    );

DROP POLICY IF EXISTS attachments_select_participant ON attachments;
CREATE POLICY attachments_select_participant ON attachments
    FOR SELECT TO margin_app
    USING (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            thread_id IS NOT NULL
            AND EXISTS (
                SELECT 1 FROM public.threads AS thread
                WHERE thread.id = attachments.thread_id
                  AND thread.repo_id = attachments.repo_id
                  AND thread.student_id = app_current_user_id()
            )
        )
    );
DROP POLICY IF EXISTS attachments_insert_participant ON attachments;
CREATE POLICY attachments_insert_participant ON attachments
    FOR INSERT TO margin_app
    WITH CHECK (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            thread_id IS NOT NULL
            AND EXISTS (
                SELECT 1 FROM public.threads AS thread
                WHERE thread.id = attachments.thread_id
                  AND thread.repo_id = attachments.repo_id
                  AND thread.student_id = app_current_user_id()
            )
        )
    );

DROP POLICY IF EXISTS repo_documents_select_visible ON repo_documents;
CREATE POLICY repo_documents_select_visible ON repo_documents
    FOR SELECT TO margin_app
    USING (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (app_is_repo_member(repo_id, app_current_user_id()) AND visibility = 'STUDENT_SAFE')
    );
DROP POLICY IF EXISTS repo_documents_insert_reviewer ON repo_documents;
CREATE POLICY repo_documents_insert_reviewer ON repo_documents
    FOR INSERT TO margin_app
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS repo_documents_update_reviewer ON repo_documents;
CREATE POLICY repo_documents_update_reviewer ON repo_documents
    FOR UPDATE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()))
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS repo_documents_delete_reviewer ON repo_documents;
CREATE POLICY repo_documents_delete_reviewer ON repo_documents
    FOR DELETE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()));

DROP POLICY IF EXISTS document_chunks_select_visible ON document_chunks;
CREATE POLICY document_chunks_select_visible ON document_chunks
    FOR SELECT TO margin_app
    USING (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            app_is_repo_member(repo_id, app_current_user_id())
            AND (
                visibility = 'STUDENT_SAFE'
                OR (
                    visibility = 'RUBRIC'
                    AND current_setting('app.student_rag_context', true) = 'true'
                    AND app_repo_allows_rubric_hints(repo_id)
                )
            )
        )
    );
DROP POLICY IF EXISTS document_chunks_insert_reviewer ON document_chunks;
CREATE POLICY document_chunks_insert_reviewer ON document_chunks
    FOR INSERT TO margin_app
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS document_chunks_update_reviewer ON document_chunks;
CREATE POLICY document_chunks_update_reviewer ON document_chunks
    FOR UPDATE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()))
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()));
DROP POLICY IF EXISTS document_chunks_delete_reviewer ON document_chunks;
CREATE POLICY document_chunks_delete_reviewer ON document_chunks
    FOR DELETE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()));

DROP POLICY IF EXISTS idempotency_keys_user_scope ON idempotency_keys;
CREATE POLICY idempotency_keys_user_scope ON idempotency_keys
    FOR ALL TO margin_app
    USING (user_id = app_current_user_id())
    WITH CHECK (user_id = app_current_user_id());

