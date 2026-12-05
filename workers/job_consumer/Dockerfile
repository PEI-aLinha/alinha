FROM python:3.12.16-slim@sha256:5e2bdb1b0d542d5039cffb8181c65930093949194a65c365dfb1b0fe13a4fa5b

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    CONTRACTS_DIR=/app/contracts/jobs

WORKDIR /app

# Build from the repo root so the contracts can be copied in:
#   docker build -f workers/job_consumer/Dockerfile .
COPY workers/job_consumer /app/worker
# Dependencies only from wheels, so no third-party setup script runs at build time, and only the hashed requirements
# files: the consumer's from its uv.lock and the provider workers' compiled under the same pins (#224).
RUN pip install --no-cache-dir --only-binary :all: --require-hashes \
      -r /app/worker/requirements.txt -r /app/worker/requirements-providers.txt \
    && pip install --no-cache-dir --only-binary :all: --no-deps /app/worker \
    && useradd --create-home worker

# Provider collectors (plugins/provider/<id>/worker, git submodules), registered through the `alinha.collectors`
# entry points. A provider without a worker package, or a submodule that was not checked out, is skipped. Nothing is
# resolved here (--no-deps): `pip check` fails the build when requirements-providers.txt misses what a worker declares
# (scripts/check-worker-requirements.sh --write). The context is bind-mounted rather than copied: with no worker
# package at all, Dockerfile.dockerignore leaves no plugins/provider in the context and a COPY of it would fail. rw
# only lets pip build in place; nothing is kept.
RUN --mount=type=bind,source=.,target=/context,rw \
    for package in /context/plugins/provider/*/worker; do \
      if [ -f "$package/pyproject.toml" ]; then \
        pip install --no-cache-dir --only-binary :all: --no-deps "$package" || exit 1; \
      fi; \
    done \
    && pip check

COPY contracts/jobs /app/contracts/jobs

USER worker
CMD ["alinha-job-consumer"]
