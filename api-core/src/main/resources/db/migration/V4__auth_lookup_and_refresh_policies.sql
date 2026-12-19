-- Authentication must locate a user before a principal ID is known. Keep these narrowly
-- scoped SECURITY DEFINER lookups; direct margin_app queries remain RLS-filtered.
ALTER TABLE users NO FORCE ROW LEVEL SECURITY;

CREATE OR REPLACE FUNCTION public.app_auth_user_by_email(p_email TEXT)
RETURNS TABLE (
    id UUID,
    email TEXT,
    display_name TEXT,
    password_hash TEXT,
    created_at TIMESTAMPTZ
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT account.id, account.email, account.display_name, account.password_hash, account.created_at
    FROM public.users AS account
    WHERE account.email = p_email
    LIMIT 1
$$;

CREATE OR REPLACE FUNCTION public.app_user_id_by_email(p_email TEXT)
RETURNS UUID
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT account.id
    FROM public.users AS account
    WHERE account.email = p_email
    LIMIT 1
$$;

CREATE OR REPLACE FUNCTION public.app_is_repo_owner(p_repo_id UUID, p_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.repositories AS repository
        WHERE repository.id = p_repo_id AND repository.owner_id = p_user_id
    )
$$;

CREATE OR REPLACE FUNCTION public.app_can_read_user_profile(p_target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.repo_memberships AS target_membership
        JOIN public.repo_memberships AS caller_membership
          ON caller_membership.repo_id = target_membership.repo_id
        WHERE target_membership.user_id = p_target_user_id
          AND caller_membership.user_id = public.app_current_user_id()
    )
$$;

REVOKE ALL ON FUNCTION public.app_auth_user_by_email(TEXT) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_user_id_by_email(TEXT) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_is_repo_owner(UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.app_can_read_user_profile(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.app_auth_user_by_email(TEXT) TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_user_id_by_email(TEXT) TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_is_repo_owner(UUID, UUID) TO margin_app;
GRANT EXECUTE ON FUNCTION public.app_can_read_user_profile(UUID) TO margin_app;

DROP POLICY IF EXISTS users_select_self ON users;
CREATE POLICY users_select_self_or_repo_peer ON users
    FOR SELECT TO margin_app
    USING (id = app_current_user_id() OR app_can_read_user_profile(id));

DROP POLICY IF EXISTS refresh_tokens_user_scope ON refresh_tokens;
CREATE POLICY refresh_tokens_user_or_presented_hash ON refresh_tokens
    FOR ALL TO margin_app
    USING (
        user_id = app_current_user_id()
        OR token_hash = NULLIF(current_setting('app.refresh_token_hash', true), '')
    )
    WITH CHECK (
        user_id = app_current_user_id()
        OR token_hash = NULLIF(current_setting('app.refresh_token_hash', true), '')
    );

-- Keep repository/member write permissions aligned with endpoint RBAC even if a future
-- data-layer path is added without the service authorization checks.
DROP POLICY IF EXISTS repositories_delete_reviewer ON repositories;
DROP POLICY IF EXISTS repositories_delete_owner ON repositories;
CREATE POLICY repositories_delete_owner ON repositories
    FOR DELETE TO margin_app
    USING (owner_id = app_current_user_id() AND app_is_repo_owner(id, app_current_user_id()));

DROP POLICY IF EXISTS repo_memberships_insert_reviewer_or_initial_owner ON repo_memberships;
CREATE POLICY repo_memberships_insert_rbac ON repo_memberships
    FOR INSERT TO margin_app
    WITH CHECK (
        (role = 'OWNER' AND user_id = app_current_user_id()
            AND app_is_repo_owner(repo_id, app_current_user_id()))
        OR (role = 'SUBMITTER' AND app_is_repo_reviewer(repo_id, app_current_user_id()))
        OR (role = 'REVIEWER' AND app_is_repo_owner(repo_id, app_current_user_id()))
    );

DROP POLICY IF EXISTS repo_memberships_update_reviewer ON repo_memberships;
CREATE POLICY repo_memberships_update_owner ON repo_memberships
    FOR UPDATE TO margin_app
    USING (app_is_repo_owner(repo_id, app_current_user_id()) AND role <> 'OWNER')
    WITH CHECK (app_is_repo_owner(repo_id, app_current_user_id()) AND role <> 'OWNER');
CREATE POLICY repo_memberships_update_reviewer_submitters ON repo_memberships
    FOR UPDATE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()) AND role = 'SUBMITTER')
    WITH CHECK (app_is_repo_reviewer(repo_id, app_current_user_id()) AND role = 'SUBMITTER');

DROP POLICY IF EXISTS repo_memberships_delete_reviewer ON repo_memberships;
CREATE POLICY repo_memberships_delete_owner ON repo_memberships
    FOR DELETE TO margin_app
    USING (app_is_repo_owner(repo_id, app_current_user_id()) AND role <> 'OWNER');
CREATE POLICY repo_memberships_delete_reviewer_submitters ON repo_memberships
    FOR DELETE TO margin_app
    USING (app_is_repo_reviewer(repo_id, app_current_user_id()) AND role = 'SUBMITTER');

