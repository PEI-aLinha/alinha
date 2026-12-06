.PHONY: help staging staging-env staging-build staging-down staging-clean staging-logs demo demo-env demo-build demo-reset demo-down

STAGING_COMPOSE := docker compose --project-name alinha-staging -f deploy/docker-compose.prod.yml -f deploy/docker-compose.staging.yml --env-file deploy/.env.staging
STAGING_NETWORK := alinha-staging-proxy

# The demo (#42, #245): the staging stack as its own compose project, with the `demo` profile and the personas.
DEMO_COMPOSE := docker compose --project-name alinha-demo -f deploy/docker-compose.prod.yml -f deploy/docker-compose.staging.yml -f deploy/docker-compose.demo.yml --env-file deploy/.env.demo
DEMO_NETWORK := alinha-demo-proxy

help:
	@echo "Local development: see README.md (docker compose -f deploy/docker-compose.dev.yml up -d)."
	@echo ""
	@echo "Production: only .github/workflows/deploy.yml, logs.yml and clean.yml (see deploy/DEPLOYMENT.md)."
	@echo ""
	@echo "Staging (production images built from this checkout, http://localhost:8088):"
	@echo "  make staging-env   - Create deploy/.env.staging with random secrets"
	@echo "  make staging-build - Build the images"
	@echo "  make staging       - Start the stack"
	@echo "  make staging-down  - Stop the stack"
	@echo "  make staging-clean - Stop the stack and delete its volumes"
	@echo "  make staging-logs  - Follow the logs"
	@echo ""
	@echo "Demo (staging with the demo organizations and personas, http://localhost:8089):"
	@echo "  make demo-env      - Create deploy/.env.demo with random secrets"
	@echo "  make demo-build    - Build the images"
	@echo "  make demo          - Start the stack"
	@echo "  make demo-reset    - Put the demo organizations back to their seed state (RESET_ARGS=--keycloak: realm too)"
	@echo "  make demo-down     - Stop the stack"

## --- Staging
# One recipe for both local stacks; the target-specific variables say which.
staging-env: ENV_FILE := deploy/.env.staging
staging-env: STACK := alinha-staging
staging-env: WEB_PORT := 8088
staging-env: NETWORK := $(STAGING_NETWORK)
staging-env: SUBNET := 231
staging-env: MAILPIT_PORT := 8026
demo-env: ENV_FILE := deploy/.env.demo
demo-env: STACK := alinha-demo
demo-env: WEB_PORT := 8089
demo-env: NETWORK := $(DEMO_NETWORK)
demo-env: SUBNET := 232
demo-env: MAILPIT_PORT := 8027
staging-env demo-env:
	@if [ -f $(ENV_FILE) ]; then echo "$(ENV_FILE) already exists"; exit 0; fi; \
	{ \
	  echo "IMAGE_PREFIX=$(STACK)"; \
	  echo "IMAGE_TAG=local"; \
	  echo "WEB_PORT=$(WEB_PORT)"; \
	  echo "MAILPIT_PORT=$(MAILPIT_PORT)"; \
	  echo "ALINHA_PUBLIC_URL=http://localhost:$(WEB_PORT)"; \
	  echo "PROXY_NETWORK=$(NETWORK)"; \
	  echo "TRUSTED_PROXY_CIDR=127.0.0.1/32"; \
	  echo "ALINHA_SUBNET=10.$(SUBNET).0.0/24"; \
	  echo "BFF_IP=10.$(SUBNET).0.10"; \
	  echo "ALINHA_TRUSTED_PROXIES=10\.$(SUBNET)\.0\.10"; \
	  echo "KEYCLOAK_ADMIN=admin"; \
	  echo "SMTP_HOST=mailpit"; \
	  echo "ALINHA_LLM_PROVIDER=fake"; \
	  echo "ALINHA_LLM_MODEL=fake"; \
	  echo "SMTP_PORT=1025"; \
	  echo "SMTP_FROM=no-reply@alinha.pt"; \
	  echo "SMTP_USERNAME=staging"; \
	  for v in POSTGRES_PASSWORD ALINHA_APP_DB_PASSWORD KEYCLOAK_DB_PASSWORD KEYCLOAK_ADMIN_PASSWORD \
	           BFF_CLIENT_SECRET KEYCLOAK_PROVISIONER_SECRET ALINHA_TEST_USER_PASSWORD BAO_ROOT_TOKEN BAO_APP_TOKEN \
	           BAO_SEED_TOKEN BAO_WORKER_TOKEN BAO_BFF_TOKEN BAO_AI_TOKEN AI_SERVICE_TOKEN SMTP_PASSWORD AUDIT_ANONYMISATION_PEPPER; do \
	    echo "$$v=$$(openssl rand -hex 24)"; \
	  done; \
	} > $(ENV_FILE) && chmod 600 $(ENV_FILE) && echo "Created $(ENV_FILE)"

staging-build: staging-env
	$(STAGING_COMPOSE) build

staging: staging-env
	@docker network inspect $(STAGING_NETWORK) >/dev/null 2>&1 || docker network create $(STAGING_NETWORK)
	$(STAGING_COMPOSE) up -d --remove-orphans --wait --wait-timeout 600

staging-down:
	$(STAGING_COMPOSE) down --remove-orphans

staging-clean:
	$(STAGING_COMPOSE) down --volumes --remove-orphans

staging-logs:
	$(STAGING_COMPOSE) logs -f

## --- Demo
demo-build: demo-env
	$(DEMO_COMPOSE) build

demo: demo-env
	@docker network inspect $(DEMO_NETWORK) >/dev/null 2>&1 || docker network create $(DEMO_NETWORK)
	$(DEMO_COMPOSE) up -d --remove-orphans --wait --wait-timeout 600

# Empties the demo tenants, then restarts app so Flyway seeds db/demo again (scripts/reset-demo.sh).
# RESET_ARGS=--keycloak also re-imports the Keycloak realm.
demo-reset: demo-env
	COMPOSE_FILE=deploy/docker-compose.prod.yml:deploy/docker-compose.staging.yml:deploy/docker-compose.demo.yml \
	  COMPOSE_PROJECT_NAME=alinha-demo COMPOSE_ENV_FILES=deploy/.env.demo ALINHA_DEMO_RESET=yes ./scripts/reset-demo.sh $(RESET_ARGS)
	$(DEMO_COMPOSE) restart app

demo-down:
	$(DEMO_COMPOSE) down --remove-orphans
