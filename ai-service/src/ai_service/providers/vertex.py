"""What the two Vertex AI adapters share: the service account and the provenance label."""

import json

from google.oauth2 import service_account
from pydantic import SecretStr

from ai_service.providers.base import ProviderError

SCOPES = ["https://www.googleapis.com/auth/cloud-platform"]


def service_account_credentials(info: SecretStr) -> service_account.Credentials:
    """Credentials from the service-account JSON held in OpenBao, in memory: no key file is ever written.

    The SDKs exchange them for short-lived OAuth tokens. A malformed secret stops the service at startup; the message
    never carries the JSON, which holds a private key.
    """
    try:
        return service_account.Credentials.from_service_account_info(json.loads(info.get_secret_value()), scopes=SCOPES)
    except (ValueError, TypeError, KeyError):
        raise ProviderError("gcp.service-account is not a valid service account JSON") from None


def provenance_model(region: str, model: str) -> str:
    """Platform, region and model, so the draft records where it was processed (RNF14)."""
    return f"vertex/{region}/{model}"
