"""Psycopg 3 async pool configured for PgBouncer transaction pooling."""

from __future__ import annotations

from typing import Any

from psycopg import AsyncConnection
from psycopg.conninfo import make_conninfo
from psycopg.rows import dict_row
from psycopg_pool import AsyncConnectionPool

from app.config import Settings


def create_pool(settings: Settings) -> AsyncConnectionPool[AsyncConnection[dict[str, Any]]]:
    conninfo = make_conninfo(
        host=settings.pgbouncer_host,
        port=settings.pgbouncer_port,
        dbname=settings.postgres_db,
        user="margin_app",
        password=settings.margin_app_password.get_secret_value(),
        connect_timeout=5,
        application_name="margin-ai-worker",
    )
    return AsyncConnectionPool(
        conninfo=conninfo,
        min_size=settings.ai_db_pool_min,
        max_size=settings.ai_db_pool_max,
        open=False,
        kwargs={"row_factory": dict_row, "prepare_threshold": None},
        name="margin-ai-worker-pool",
    )


async def set_rls_context(
    conn: AsyncConnection[Any], user_id: str, *, student_rag_context: bool = False
) -> None:
    async with conn.cursor() as cursor:
        await cursor.execute(
            "SELECT set_config('app.current_user_id', %s, true)", (user_id,)
        )
        await cursor.execute(
            "SELECT set_config('app.student_rag_context', %s, true)",
            ("true" if student_rag_context else "",),
        )

