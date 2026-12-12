"""Service configuration, read from environment variables.

Secrets are not configured here: the LLM API key is read from OpenBao
(see secrets.py). Only the address and token to reach OpenBao come from env.
"""

from functools import lru_cache
from pathlib import Path
from typing import Literal
from urllib.parse import SplitResult, urlsplit

from pydantic import Field, SecretStr, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

# Hosts approved to receive client context: the LLM must process data in the EU (issue #31).
# Kept in code, not env, so approving a new provider needs a reviewed PR.
# Hosts are matched exactly (no wildcards). Add one only after checking where the provider
# processes and stores the data, and record that in ai-service/README.md.
EU_LLM_HOSTS: frozenset[str] = frozenset({
    "api.mistral.ai",    # Mistral AI (FR), La Plateforme
    "api.scaleway.ai",   # Scaleway (FR), Generative APIs
})

# Google Cloud regions approved for Vertex AI (anthropic_vertex, gemini_vertex; issue #146): the model must process
# data in the EU. Kept in code, like EU_LLM_HOSTS, so a new region needs a reviewed PR. `global` is not here on purpose:
# it lets Google serve the request from any region. Before adding one, check the chosen models are served there.
EU_LLM_REGIONS: frozenset[str] = frozenset({
    "europe-west1",  # Belgium
    "europe-west4",  # Netherlands
    "europe-west9",  # Paris
})

VERTEX_PROVIDERS = ("anthropic_vertex", "gemini_vertex")

# Loopback, for a model on the developer's machine (vLLM, Ollama). Never part of the
# production allowlist: accepted only with ALLOW_LOCAL_LLM=true, which the Dockerfile sets
# to false. Plain http and any port are allowed here, since the traffic stays on the machine.
LOCAL_LLM_HOSTS: frozenset[str] = frozenset({"localhost", "127.0.0.1"})

# Hosts outside the EU, for environments that hold demo data only (never client data), such as dev
# and the current demo deployment. Accepted only with LLM_PROVIDER=anthropic and ALLOW_NON_EU_LLM=true;
# the Dockerfile sets it to false, so an environment must opt in explicitly.
NON_EU_LLM_HOSTS: frozenset[str] = frozenset({"api.anthropic.com"})
ANTHROPIC_DEFAULT_BASE_URL = "https://api.anthropic.com"
ANTHROPIC_DEFAULT_MODEL = "claude-sonnet-5-5"


class Settings(BaseSettings):
    # Validation errors must never echo the env values: BAO_TOKEN would end up in the logs.
    model_config = SettingsConfigDict(hide_input_in_errors=True)

    # Which adapter to use. Required, with no default: a production image that forgets it
    # must fail to start, not serve fake drafts. "fake" never calls a real model (dev/tests).
    llm_provider: Literal["fake", "openai_compat", "anthropic", "anthropic_vertex", "gemini_vertex"]
    llm_base_url: str | None = None  # host must be in EU_LLM_HOSTS
    llm_model: str | None = None
    # Vertex AI only (anthropic_vertex, gemini_vertex): the Google Cloud project and an approved EU region.
    llm_gcp_project: str | None = None
    llm_region: str | None = None
    # A 28-action roadmap or explanation is 1,600-3,000 output tokens: 50-100 s at 30-60 tokens/s
    # (measured for #312). The core's alinha.ai-service.read-timeout (125 s, backend/app application.yml)
    # sits a margin above this, so a slow LLM ends here as 504 provider_timeout first. Change the
    # two together.
    llm_timeout_seconds: float = Field(default=120.0, gt=0)
    # Dev only: lets LLM_BASE_URL point at a model on this machine (see LOCAL_LLM_HOSTS).
    allow_local_llm: bool = False
    # Demo data only: lets LLM_PROVIDER=anthropic reach a host outside the EU (see NON_EU_LLM_HOSTS).
    allow_non_eu_llm: bool = False
    # Dev/tests only: "fake" serves placeholder drafts that look real (aiGenerated, provenance),
    # so it needs this explicit opt-in. The Dockerfile sets it to false.
    allow_fake_llm: bool = False
    # Demo only: how long the "fake" provider waits before each answer, so the chat's progress effects can be seen
    # (it answers instantly otherwise). Read as STACK_FAKE_LLM_DELAY_MS; no effect on any other provider.
    fake_llm_delay_ms: int = Field(default=0, ge=0, le=60_000, validation_alias="STACK_FAKE_LLM_DELAY_MS")
    # Caps the paid output of each completion. Sized for the largest structured draft accepted
    # (structured.MAX_ACTIONS = 100) with explanation.v1, 3-5 sentences per action: about 200 tokens
    # each with its JSON, so 20,000. Estimated from characters (about 3 per token in Portuguese), not
    # yet measured on a real model. For scale: the hand-written roadmap.v3 reference for the 28 actions
    # of eval/rui-componentes-agueda.json has rationales of 134 characters on average (197 at most),
    # and the whole demo roadmap (basic and substantial) has 70 actions.
    llm_max_output_tokens: int = Field(default=24576, gt=0, le=32768)

    # Anthropic prompt caching (anthropic, anthropic_vertex): marks the tools, the system prompt and the question's
    # context so the model calls of one question read them from the cache (cheaper, faster). Other providers ignore it.
    llm_prompt_cache: bool = True

    # Safety net against huge bodies sent to a paid LLM (413). Generous on purpose: the full
    # assessment of every framework is estimated at ~150 KB. The real per-model budget belongs
    # in the core's AI Gateway, which knows the model's context window.
    max_request_bytes: int = Field(default=262_144, gt=0)

    # Knowledge base of reference legislation (RAG). Read-only: generated by scripts/ingest.py.
    knowledge_dir: Path = Path(__file__).resolve().parents[2] / "knowledge" / "index"
    knowledge_top_k: int = Field(default=8, gt=0, le=50)  # least excerpts per draft (drafts.excerpt_budget)
    # Score below which an excerpt is not relevant enough to send: 60% embedding cosine and 40% keyword coverage
    # (knowledge/index.py, LEXICAL_WEIGHT), so it is lower than a cosine alone. Measured with the real model over
    # eval/questions.yaml: every expected source scores >= 0.29, off-topic questions top out at 0.31 (README, "Thresholds").
    knowledge_min_score: float = Field(default=0.28, ge=-1.0, le=1.0)
    # A legal answer whose best cited excerpt scores below this suggests handing the conversation to a consultant
    # (handoff reason low_confidence). A retrieval signal, never the model's own confidence. Measured: the median
    # correct top hit scores 0.57 and its 10th percentile 0.42; below 0.40 the best excerpt is rarely the right one.
    knowledge_low_score: float = Field(default=0.40, ge=-1.0, le=1.0)

    # OpenBao (NFR09). Dev values are seeded by deploy/openbao/init.sh.
    bao_addr: str = "http://localhost:8200"
    bao_token: SecretStr | None = None
    bao_secret_path: str = "alinha/ai-service"  # KV v2 path under the "secret" mount
    bao_api_key_field: str = "llm.api-key"
    # Vertex AI authenticates with a Google service account (JSON), not an API key.
    bao_gcp_service_account_field: str = "gcp.service-account"
    # Shared with the core's AI Gateway, which sends it as "Authorization: Bearer ...".
    bao_service_token_field: str = "service.token"

    @property
    def effective_llm_base_url(self) -> str:
        """LLM_BASE_URL, or Anthropic's API for LLM_PROVIDER=anthropic when it is not set."""
        if self.llm_base_url:
            return self.llm_base_url
        return ANTHROPIC_DEFAULT_BASE_URL if self.llm_provider == "anthropic" else ""

    @property
    def effective_llm_model(self) -> str:
        """LLM_MODEL, or ANTHROPIC_DEFAULT_MODEL for LLM_PROVIDER=anthropic when it is not set."""
        if self.llm_model:
            return self.llm_model
        return ANTHROPIC_DEFAULT_MODEL if self.llm_provider == "anthropic" else ""

    @model_validator(mode="after")
    def _check(self) -> "Settings":
        # Every provider needs OpenBao: the service token the AI Gateway sends is read there.
        if not self.bao_token:
            raise ValueError(
                "BAO_TOKEN is required for every LLM_PROVIDER: the service token is read from OpenBao"
            )
        if self.llm_provider == "fake":
            if not self.allow_fake_llm:
                raise ValueError(
                    "LLM_PROVIDER=fake is for dev and tests; set ALLOW_FAKE_LLM=true to use it"
                )
            return self
        is_dev = self.llm_provider == "anthropic"
        if is_dev and not self.allow_non_eu_llm:
            raise ValueError(
                "LLM_PROVIDER=anthropic processes data outside the EU (demo data only); "
                "set ALLOW_NON_EU_LLM=true to use it"
            )

        if self.llm_provider in VERTEX_PROVIDERS:
            missing = [
                name
                for name, value in (
                    ("LLM_MODEL", self.llm_model),
                    ("LLM_GCP_PROJECT", self.llm_gcp_project),
                    ("LLM_REGION", self.llm_region),
                )
                if not value
            ]
            if missing:
                raise ValueError(f"LLM_PROVIDER={self.llm_provider} requires: {', '.join(missing)}")
            if self.llm_base_url:
                raise ValueError(f"LLM_BASE_URL is not used by LLM_PROVIDER={self.llm_provider}; set LLM_REGION")
            if self.llm_region not in EU_LLM_REGIONS:
                raise ValueError(
                    f"LLM_REGION '{self.llm_region}' is not in EU_LLM_REGIONS (config.py): "
                    "the LLM must process data in the EU"
                )
            return self

        # anthropic has defaults for both (effective_llm_base_url, effective_llm_model).
        required = () if is_dev else (
            ("LLM_BASE_URL", self.llm_base_url),
            ("LLM_MODEL", self.llm_model),
        )
        missing = [name for name, value in required if not value]
        if missing:
            raise ValueError(f"LLM_PROVIDER={self.llm_provider} requires: {', '.join(missing)}")
        _check_llm_url(self.effective_llm_base_url, allow_local=self.allow_local_llm, allow_dev=is_dev)
        return self


def _check_llm_url(url: str, *, allow_local: bool, allow_dev: bool = False) -> None:
    """The API key and client context go to this URL, so it must be an approved EU host over TLS.

    With ``allow_non_eu`` (LLM_PROVIDER=anthropic, already gated by ALLOW_NON_EU_LLM) only NON_EU_LLM_HOSTS
    are accepted.
    """
    parts = urlsplit(url)
    host = (parts.hostname or "").lower()
    if allow_dev:
        if host not in NON_EU_LLM_HOSTS:
            raise ValueError(f"LLM_BASE_URL host '{host}' is not in NON_EU_LLM_HOSTS (config.py)")
        _check_remote_url(parts, host)
        return
    local = host in LOCAL_LLM_HOSTS
    if local and not allow_local:
        raise ValueError(
            f"LLM_BASE_URL host '{host}' is local; set ALLOW_LOCAL_LLM=true (dev only) to use it"
        )
    if not local and host not in EU_LLM_HOSTS:
        raise ValueError(
            f"LLM_BASE_URL host '{host}' is not in EU_LLM_HOSTS (config.py): "
            "the LLM must process data in the EU"
        )
    if parts.username is not None or parts.password is not None:
        raise ValueError("LLM_BASE_URL must not contain credentials; the API key comes from OpenBao")

    if not local:
        _check_remote_url(parts, host)
        return
    # Plain HTTP only where the traffic never leaves the machine.
    if parts.scheme not in ("http", "https"):
        raise ValueError("LLM_BASE_URL must use http or https")
    _port(parts)


def _check_remote_url(parts: SplitResult, host: str) -> None:
    if parts.username is not None or parts.password is not None:
        raise ValueError("LLM_BASE_URL must not contain credentials; the API key comes from OpenBao")
    if parts.scheme != "https":
        raise ValueError(f"LLM_BASE_URL must use https for '{host}'")
    if _port(parts) not in (None, 443):
        raise ValueError(f"LLM_BASE_URL must use the default https port for '{host}'")


def _port(parts: SplitResult) -> int | None:
    try:
        return parts.port
    except ValueError:
        raise ValueError("LLM_BASE_URL has an invalid port") from None


@lru_cache
def get_settings() -> Settings:
    return Settings()
