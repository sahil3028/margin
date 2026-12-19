FROM ghcr.io/astral-sh/uv:0.13.5 AS uv
FROM python:3.14-slim-bookworm AS build

COPY --from=uv /uv /uvx /usr/local/bin/
ENV UV_PROJECT_ENVIRONMENT=/opt/venv \
    UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_NO_DEV=1

WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project
COPY app/ app/

FROM python:3.14-slim-bookworm AS runtime

ENV PATH="/opt/venv/bin:${PATH}" \
    PYTHONPATH=/app \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

RUN groupadd --system --gid 10001 margin \
    && useradd --system --uid 10001 --gid margin --home-dir /app --shell /usr/sbin/nologin margin
WORKDIR /app
COPY --from=build --chown=margin:margin /opt/venv /opt/venv
COPY --from=build --chown=margin:margin /app/app /app/app
USER 10001:10001

EXPOSE 8001
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8001/health', timeout=3)"]

CMD ["uvicorn", "app.api:app", "--host", "0.0.0.0", "--port", "8001"]
