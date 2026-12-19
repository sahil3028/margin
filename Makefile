SHELL := /bin/sh
COMPOSE := docker compose
COMPOSE_WITH_OBS := docker compose -f docker-compose.yml -f docker-compose.obs.yml

.PHONY: env infra-up obs-up down reset-volumes verify-infra psql-migrator psql-app api-test api-run ai-test ai-lint ai-run evals-run bench-run web-install web-dev web-build web-lint prod-config prod-up prod-down

env:
	@test -f .env || cp .env.example .env

infra-up: env
	$(COMPOSE) up -d

obs-up: env
	$(COMPOSE_WITH_OBS) up -d

down: env
	$(COMPOSE_WITH_OBS) down --remove-orphans

reset-volumes: env
	$(COMPOSE_WITH_OBS) down --volumes --remove-orphans

verify-infra: env
	$(COMPOSE) ps
	$(COMPOSE) exec -T postgres sh -ec 'pg_isready -U "$$POSTGRES_USER" -d "$$POSTGRES_DB"'
	$(COMPOSE) exec -T postgres sh -ec 'pg_isready -h pgbouncer -p 5432 -U margin_app -d "$$POSTGRES_DB"'

psql-migrator: env
	$(COMPOSE) exec -it postgres sh -ec 'exec psql -U margin_migrator -d "$$POSTGRES_DB"'

psql-app: env
	$(COMPOSE) exec -it postgres sh -ec 'exec psql -h pgbouncer -p 5432 -U margin_app -d "$$POSTGRES_DB"'

api-test:
	cd api-core && ./mvnw test

api-run: env
	cd api-core && set -a && . ../.env && set +a && ./mvnw spring-boot:run

ai-test:
	cd ai-worker && uv run pytest -v

ai-lint:
	cd ai-worker && uv run ruff check . && uv run mypy app

ai-run: env
	cd ai-worker && set -a && . ../.env && set +a && uv run uvicorn app.api:app --host 0.0.0.0 --port "$${AI_WORKER_PORT:-8001}"

evals-run: env
	cd ai-worker && set -a && . ../.env && set +a && uv run python ../evals/run_evals.py

bench-run: env
	./benchmarks/run-benchmark.sh

web-install:
	cd web && npm install

web-dev:
	@test -f web/.env.local || cp web/.env.local.example web/.env.local
	cd web && npm run dev

web-build:
	@test -f web/.env.local || cp web/.env.local.example web/.env.local
	cd web && npm run build

web-lint:
	cd web && npm run lint

prod-config:
	@test -f .env.prod || { echo "Copy .env.prod.example to .env.prod and replace every placeholder first." >&2; exit 1; }
	docker compose --env-file .env.prod -f docker-compose.prod.yml config --quiet

prod-up:
	@test -f .env.prod || { echo "Copy .env.prod.example to .env.prod and replace every placeholder first." >&2; exit 1; }
	docker compose --env-file .env.prod -f docker-compose.prod.yml up -d --build

prod-down:
	docker compose --env-file .env.prod -f docker-compose.prod.yml down

