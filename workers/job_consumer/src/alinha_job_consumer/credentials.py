"""Read a provider's per-tenant credential from OpenBao (docs/jobs.md, "Credentials for a collector").

The path is built from the envelope's `tenantId` (stamped by the core) and `provider`, never from `connectionRef`,
so a payload cannot point a collector at another tenant's or another provider's secret. The worker's token can only
read `secret/data/tenants/+/providers/+` and, for a provider's own platform credential (e.g. a GitHub App's private
key, set by the operators), `secret/data/providers/+` (deploy/openbao/alinha-worker.hcl).

That token can read every tenant's and every provider's secret, so both readers only answer for the job the consumer
is running in this thread (`job_scope`): a collector bug cannot read another tenant's credential or another
provider's platform credential. This is a guard against mistakes, not a sandbox: collectors run in this process, so a
malicious package could still reach the token. Only install reviewed provider packages.
"""
from __future__ import annotations

import contextlib
import contextvars
import json
import os
import re
import threading
import urllib.error
import urllib.request
import uuid
from typing import Any, Callable, Iterator

from .collectors import CollectorError, TransientError

# Same rule as the app's OpenBaoTenantSecretStore.
_PROVIDER_ID = re.compile(r"[a-z0-9][a-z0-9-]{0,62}")
_TIMEOUT_S = 10.0

# (url, token) -> (status, body); replaced in tests.
Fetch = Callable[[str, str], tuple[int, bytes]]

# Backstop only: a collector must never put a credential in an error message (collectors.CollectorError). This catches
# the mistakes it can see. Every credential value this worker has read, or a collector minted and passed to
# `remember_secret` (bounded, oldest forgotten first), makes a `CollectorError` message that echoes it be dropped
# before it reaches the job result (consumer.py). Shorter values are ids and flags, not secrets. A token minted
# without `remember_secret` and not shaped like a known one gets through, and a harmless message that only looks like
# a credential is dropped too: the job result then carries the generic message, which is the safe side.
_MIN_SECRET_LENGTH = 8
_MAX_REMEMBERED = 10_000
_seen: dict[str, None] = {}
_seen_lock = threading.Lock()
# Shapes of well-known credentials a collector may hold without reading them here (e.g. a minted installation token).
_CREDENTIAL_SHAPES = re.compile(
    r"(gh[pousr]_|github_pat_|glpat-|-----BEGIN [A-Z ]*PRIVATE KEY|\bBearer\s+\S|[?&](access_)?token=)", re.IGNORECASE
)


def mentions_a_credential(text: str) -> bool:
    """True when `text` contains a credential this worker read, or something shaped like one."""
    if _CREDENTIAL_SHAPES.search(text):
        return True
    with _seen_lock:
        values = list(_seen)
    return any(value in text for value in values)


def remember_secret(value: str) -> None:
    """Register a credential a collector obtained itself (e.g. a minted installation or OAuth token), so an error
    message that echoes it is dropped like one read from OpenBao."""
    _remember({"minted": value})


def _remember(data: dict[str, str]) -> None:
    with _seen_lock:
        for value in data.values():
            if len(value) >= _MIN_SECRET_LENGTH:
                _seen.pop(value, None)
                _seen[value] = None
        while len(_seen) > _MAX_REMEMBERED:
            del _seen[next(iter(_seen))]


# (tenantId, provider) of the job running in this context; set by the consumer around each collector call.
_current_job: contextvars.ContextVar[tuple[str, str] | None] = contextvars.ContextVar("alinha_job", default=None)


@contextlib.contextmanager
def job_scope(envelope: dict[str, Any]) -> Iterator[None]:
    """Let the code run inside this block read the credentials of `envelope`'s tenant and provider, and no others.

    A context variable: threads the collector starts itself do not inherit it, so they cannot read credentials.
    """
    tenant_id = _canonical_uuid(envelope.get("tenantId"))
    provider = envelope.get("provider")
    scope = (tenant_id, provider) if tenant_id and isinstance(provider, str) else None
    token = _current_job.set(scope)
    try:
        yield
    finally:
        _current_job.reset(token)


def _require_scope(provider: str, tenant_id: str | None = None) -> None:
    scope = _current_job.get()
    if scope is None or scope[1] != provider or (tenant_id is not None and scope[0] != tenant_id):
        raise CollectorError("invalid_connection_ref", "a collector may only read its own job's credentials")


def connection_ref(provider: str) -> str:
    """The only `connectionRef` a job for `provider` may carry."""
    return f"providers/{provider}"


def provider_secret(envelope: dict[str, Any], fetch: Fetch | None = None) -> dict[str, str]:
    """The credential the app stored for this job's tenant and provider.

    Only for the job running now (`job_scope`). Raises `CollectorError` (not retryable) when the job does not
    reference its own provider's credential, when nothing is stored, or when the worker is not configured; `TransientError` when OpenBao does not answer.
    """
    tenant_id = _canonical_uuid(envelope.get("tenantId"))
    provider = envelope.get("provider")
    if not (isinstance(provider, str) and _PROVIDER_ID.fullmatch(provider) and tenant_id):
        raise CollectorError("invalid_connection_ref", "the job does not name a tenant and provider")
    if envelope.get("connectionRef") != connection_ref(provider):
        raise CollectorError("invalid_connection_ref", f"connectionRef must be {connection_ref(provider)}")
    _require_scope(provider, tenant_id)

    return _read(f"tenants/{tenant_id}/providers/{provider}", "connection_not_found", fetch)


def platform_secret(provider: str, fetch: Fetch | None = None) -> dict[str, str]:
    """The provider's own credential, the same for every tenant (`secret/providers/<provider>`, set by operators).

    Only for the provider of the job running now (`job_scope`). Raises `CollectorError("provider_not_configured")`
    when nothing is stored there.
    """
    if not (isinstance(provider, str) and _PROVIDER_ID.fullmatch(provider)):
        raise CollectorError("invalid_connection_ref", "invalid provider id")
    _require_scope(provider)
    return _read(f"providers/{provider}", "provider_not_configured", fetch)


def _read(path: str, missing: str, fetch: Fetch | None) -> dict[str, str]:
    address = os.environ.get("BAO_ADDR", "").rstrip("/")
    token = os.environ.get("BAO_TOKEN", "")
    if not (address and token):
        raise CollectorError("secrets_unavailable", "the worker has no OpenBao address or token")

    status, body = (fetch or _fetch)(f"{address}/v1/secret/data/{path}", token)
    if status == 404:
        raise CollectorError(missing, "no credential is stored there")
    if status in (401, 403):
        raise CollectorError("secrets_unavailable", "the worker's OpenBao token was refused")
    if status >= 500 or status == 429:
        raise TransientError(f"OpenBao answered {status}")
    if status != 200:
        raise CollectorError("secrets_unavailable", f"OpenBao answered {status}")
    return _data(body)


def _data(body: bytes) -> dict[str, str]:
    try:
        data = json.loads(body)["data"]["data"]
    except (ValueError, KeyError, TypeError):
        raise CollectorError("secrets_unavailable", "OpenBao answered an unexpected body") from None
    if not isinstance(data, dict) or not all(isinstance(k, str) and isinstance(v, str) for k, v in data.items()):
        raise CollectorError("secrets_unavailable", "the stored credential is not a map of strings")
    _remember(data)
    return data


def _fetch(url: str, token: str) -> tuple[int, bytes]:
    request = urllib.request.Request(url, headers={"X-Vault-Token": token}, method="GET")
    try:
        with urllib.request.urlopen(request, timeout=_TIMEOUT_S) as response:  # noqa: S310 - URL from BAO_ADDR
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, b""
    except (urllib.error.URLError, TimeoutError, OSError) as error:
        raise TransientError("OpenBao is unreachable") from error


def _canonical_uuid(value: Any) -> str | None:
    """`value` as a lowercase, hyphenated UUID, or None. The path is built from this form only, so the forms
    `uuid.UUID` also parses (uppercase, no hyphens, braces, `urn:uuid:`) still find the stored credential."""
    if not isinstance(value, str):
        return None
    try:
        return str(uuid.UUID(value))
    except ValueError:
        return None
