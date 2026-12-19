"""Standalone entrypoint for running only the Redis ingestion consumer."""

from __future__ import annotations

import asyncio
import logging
from typing import Any

import boto3
from botocore.config import Config as BotoConfig
from redis.asyncio import Redis

from app.config import Settings, get_settings
from app.db import create_pool
from app.embeddings import create_embedding_provider
from app.llm import LlmClient, create_llm_client
from app.rag.retriever import HybridRetriever
from app.triage import TriageWorker
from app.worker import IngestionWorker


async def run_worker(settings: Settings | None = None) -> None:
    runtime_settings = settings or get_settings()
    pool = create_pool(runtime_settings)
    redis_client: Redis | None = None
    s3_client: Any | None = None
    llm: LlmClient | None = None
    try:
        await pool.open(wait=True)
        redis_client = Redis.from_url(runtime_settings.redis_url, decode_responses=True)
        await redis_client.ping()
        s3_client = boto3.client(
            "s3",
            endpoint_url=runtime_settings.s3_endpoint,
            region_name=runtime_settings.s3_region,
            aws_access_key_id=runtime_settings.s3_access_key,
            aws_secret_access_key=runtime_settings.s3_secret_key.get_secret_value(),
            config=BotoConfig(s3={"addressing_style": "path"}, signature_version="s3v4"),
        )
        embeddings = create_embedding_provider(runtime_settings)
        llm = create_llm_client(runtime_settings)
        worker = IngestionWorker(
            settings=runtime_settings,
            pool=pool,
            redis=redis_client,
            s3_client=s3_client,
            embeddings=embeddings,
            llm=llm,
        )
        retriever = HybridRetriever(pool, embeddings)
        triage_worker = TriageWorker(
            settings=runtime_settings,
            pool=pool,
            redis=redis_client,
            retriever=retriever,
            llm=llm,
        )
        logging.getLogger(__name__).info("Starting standalone Margin background workers")
        await asyncio.gather(worker.run(), triage_worker.run())
    finally:
        if redis_client is not None:
            await redis_client.aclose()
        if s3_client is not None:
            s3_client.close()
        await pool.close()
        if llm is not None:
            await llm.aclose()


def main() -> None:
    logging.basicConfig(level=logging.INFO)
    asyncio.run(run_worker())


if __name__ == "__main__":
    main()
