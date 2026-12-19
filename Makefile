SHELL := /bin/sh
COMPOSE := docker compose
COMPOSE_WITH_OBS := docker compose -f docker-compose.yml -f docker-compose.obs.yml

.PHONY: env infra-up obs-up down reset-volumes verify-infra psql-migrator psql-app api-test api-run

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

