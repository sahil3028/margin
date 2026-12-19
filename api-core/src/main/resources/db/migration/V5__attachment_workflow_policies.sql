-- Allow an uploader to attach a READY, repo-scoped file to a newly-created thread.
-- Ordinary thread-bound access remains participant-scoped; reviewers retain repo access.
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
        OR (
            thread_id IS NULL
            AND uploaded_by = app_current_user_id()
            AND app_is_repo_member(repo_id, app_current_user_id())
        )
    );

DROP POLICY IF EXISTS attachments_insert_participant ON attachments;
CREATE POLICY attachments_insert_participant ON attachments
    FOR INSERT TO margin_app
    WITH CHECK (
        uploaded_by = app_current_user_id()
        AND (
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
            OR (thread_id IS NULL AND app_is_repo_member(repo_id, app_current_user_id()))
        )
    );

CREATE POLICY attachments_update_participant ON attachments
    FOR UPDATE TO margin_app
    USING (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            uploaded_by = app_current_user_id()
            AND (
                thread_id IS NULL
                OR EXISTS (
                    SELECT 1 FROM public.threads AS thread
                    WHERE thread.id = attachments.thread_id
                      AND thread.repo_id = attachments.repo_id
                      AND thread.student_id = app_current_user_id()
                )
            )
        )
    )
    WITH CHECK (
        app_is_repo_reviewer(repo_id, app_current_user_id())
        OR (
            uploaded_by = app_current_user_id()
            AND (
                thread_id IS NULL
                OR EXISTS (
                    SELECT 1 FROM public.threads AS thread
                    WHERE thread.id = attachments.thread_id
                      AND thread.repo_id = attachments.repo_id
                      AND thread.student_id = app_current_user_id()
                )
            )
        )
    );
