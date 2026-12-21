"""Swappable, normalized 384-dimensional embedding providers."""

from __future__ import annotations

import asyncio
import hashlib
import math
import random
import re
from collections.abc import Sequence
from typing import Any, Protocol

from app.config import Settings

TOKEN_RE = re.compile(r"[\w]+", re.UNICODE)
VECTOR_DIM = 384


class EmbeddingProvider(Protocol):
    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]: ...

    async def embed_query(self, text: str) -> list[float]: ...


def normalize(vector: Sequence[float]) -> list[float]:
    if len(vector) != VECTOR_DIM:
        raise ValueError(f"Embedding dimension must be {VECTOR_DIM}; received {len(vector)}")
    norm = math.sqrt(sum(float(value) * float(value) for value in vector))
    if norm == 0:
        return [0.0] * VECTOR_DIM
    return [float(value) / norm for value in vector]


class MockEmbeddingProvider:
    """Stable hashed token/ngram features; requires no model downloads."""

    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        return [self._embed(text) for text in texts]

    async def embed_query(self, text: str) -> list[float]:
        return self._embed(text)

    @staticmethod
    def _embed(text: str) -> list[float]:
        tokens = [token.lower() for token in TOKEN_RE.findall(text)]
        features = list(tokens)
        features.extend(
            f"{left}_{right}" for left, right in zip(tokens, tokens[1:], strict=False)
        )
        for token in tokens:
            if len(token) >= 4:
                features.extend(token[index : index + 3] for index in range(len(token) - 2))
        vector = [0.0] * VECTOR_DIM
        for feature in features:
            digest = hashlib.blake2b(feature.encode("utf-8"), digest_size=8).digest()
            index = int.from_bytes(digest[:4], "big") % VECTOR_DIM
            vector[index] += 1.0
        return normalize(vector)


class FastEmbedProvider:
    def __init__(self) -> None:
        self._model: Any | None = None
        self._lock = asyncio.Lock()

    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        if not texts:
            return []
        async with self._lock:
            return await asyncio.to_thread(self._embed_sync, list(texts))

    async def embed_query(self, text: str) -> list[float]:
        return (await self.embed_documents([text]))[0]

    def _embed_sync(self, texts: list[str]) -> list[list[float]]:
        try:
            if self._model is None:
                from fastembed import TextEmbedding

                self._model = TextEmbedding(
                    model_name="BAAI/bge-small-en-v1.5", providers=["CPUExecutionProvider"]
                )
            embeddings = list(self._model.embed(texts))
        except ImportError as exc:
            raise RuntimeError(
                "EMBEDDING_PROVIDER=local requires installing the optional [local-embed] extra"
            ) from exc
        return [normalize([float(value) for value in embedding]) for embedding in embeddings]


class GeminiEmbeddingProvider:
    def __init__(self, settings: Settings) -> None:
        try:
            from google import genai
        except ImportError as exc:  # pragma: no cover - core dependency is locked
            raise RuntimeError("google-genai is required for Gemini embeddings") from exc
        if settings.gemini_api_key is None:
            raise ValueError("GEMINI_API_KEY is required when EMBEDDING_PROVIDER=gemini")
        self._client = genai.Client(api_key=settings.gemini_api_key.get_secret_value())
        self._settings = settings

    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        if not texts:
            return []
        for attempt in range(4):
            try:
                from google.genai import types
                
                response = await self._client.aio.models.embed_content(
                    model=self._settings.gemini_embedding_model,
                    contents=[
                        types.Content(parts=[types.Part.from_text(text=t)])
                        for t in texts
                    ],
                    config={"output_dimensionality": VECTOR_DIM},
                )
                embeddings = getattr(response, "embeddings", None) or []
                if len(embeddings) != len(texts):
                    raise RuntimeError("Gemini returned an unexpected number of embeddings")
                return [normalize(list(item.values or [])) for item in embeddings]
            except Exception as exc:
                if attempt == 3 or not _is_retryable(exc):
                    raise
                await asyncio.sleep(min(0.25 * (2**attempt) + random.random() * 0.25, 4.0))
        raise RuntimeError("Gemini embedding retries were exhausted")

    async def embed_query(self, text: str) -> list[float]:
        return (await self.embed_documents([text]))[0]


def create_embedding_provider(settings: Settings) -> EmbeddingProvider:
    if settings.embedding_provider == "mock":
        return MockEmbeddingProvider()
    if settings.embedding_provider == "local":
        return FastEmbedProvider()
    return GeminiEmbeddingProvider(settings)


def _is_retryable(error: BaseException) -> bool:
    status = getattr(error, "code", None) or getattr(error, "status_code", None)
    if status is None:
        response = getattr(error, "response", None)
        status = getattr(response, "status_code", None)
    try:
        status_code = int(str(status))
        return status_code == 429 or status_code in {500, 502, 503, 504}
    except (TypeError, ValueError):
        return isinstance(error, (TimeoutError, ConnectionError))

