"""The risk-scenario task: a proposed scenario, financial impact range and mitigation for one risk of the register.

context.untrusted.risk is what people wrote in the register (data), and context.untrusted.organizationProfile is the
organization's sector and size as codes. The core sends within these limits (contracts/ai/ai-service.v1.yaml); a request
outside them is refused before the model (HTTP 422 invalid_request), and a model answer outside them is refused as a whole
(HTTP 502 invalid_draft). The amounts are the model's estimates: this module only checks that they are whole euros in the
register's own range and that the minimum is not above the maximum. Messages never echo the data.

Everything here is pure: no I/O, no model call.
"""

import json
from typing import Any

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel

from ai_service.structured import InvalidContext, InvalidDraft

RISK_SCENARIO_TASK = "risk-scenario"

# The same ranges as the register's own fields (risk-assets: THREAT_MAX, VULNERABILITY_MAX, DESCRIPTION_MAX, EXPOSURE_MAX_EUR).
MAX_THREAT_CHARS = 200
MAX_VULNERABILITY_CHARS = 500
MAX_DESCRIPTION_CHARS = 2000
MAX_ASSET_NAME_CHARS = 200
MAX_CODE_CHARS = 60
MAX_SCENARIO_CHARS = 1500
MIN_MITIGATION_CHARS = 5
MAX_MITIGATION_CHARS = 1000
MAX_EUR = 1_000_000_000

_RISK_TEXT_LIMITS = {
    "threat": MAX_THREAT_CHARS,
    "vulnerability": MAX_VULNERABILITY_CHARS,
    "description": MAX_DESCRIPTION_CHARS,
    "assetName": MAX_ASSET_NAME_CHARS,
    "assetType": MAX_CODE_CHARS,
    "assetCriticality": 20,
}
_PROFILE_LIMITS = {"sector": MAX_CODE_CHARS, "subsector": MAX_CODE_CHARS, "sizeClass": 20}


class RiskScenario(BaseModel):
    """Mirrors RiskScenario in contracts/ai/ai-service.v1.yaml."""

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    scenario: str = Field(min_length=1, max_length=MAX_SCENARIO_CHARS)
    impact_min_eur: int = Field(ge=0, le=MAX_EUR)
    impact_max_eur: int = Field(ge=0, le=MAX_EUR)
    mitigation: str = Field(min_length=MIN_MITIGATION_CHARS, max_length=MAX_MITIGATION_CHARS)
    mitigation_cost_eur: int = Field(ge=0, le=MAX_EUR)


def _untrusted(context: dict[str, Any]) -> dict[str, Any]:
    untrusted = context.get("untrusted")
    return untrusted if isinstance(untrusted, dict) else {}


def check_risk_scenario_context(context: dict[str, Any]) -> None:
    """Raises InvalidContext when context.untrusted.risk or the profile break the contract."""
    untrusted = _untrusted(context)
    risk = untrusted.get("risk")
    if not isinstance(risk, dict):
        raise InvalidContext("context.untrusted.risk must be an object")
    threat = risk.get("threat")
    if not isinstance(threat, str) or not threat.strip():
        raise InvalidContext("context.untrusted.risk needs a threat")
    for key, limit in _RISK_TEXT_LIMITS.items():
        value = risk.get(key)
        if value is not None and (not isinstance(value, str) or len(value) > limit):
            raise InvalidContext(f"context.untrusted.risk.{key} must be a text of at most {limit} characters")
    for key in ("likelihood", "impact"):
        value = risk.get(key)
        if value is not None and (isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= 5):
            raise InvalidContext(f"context.untrusted.risk.{key} must be a whole number from 1 to 5")
    profile = untrusted.get("organizationProfile")
    if profile is None:
        return
    if not isinstance(profile, dict):
        raise InvalidContext("context.untrusted.organizationProfile must be an object")
    for key, limit in _PROFILE_LIMITS.items():
        value = profile.get(key)
        if value is not None and (not isinstance(value, str) or len(value) > limit):
            raise InvalidContext(f"context.untrusted.organizationProfile.{key} must be a short text")


def _whole_euros(value: Any, name: str) -> int:
    # A number written as 8000.0 is accepted; a fraction, a string or a boolean is the model's mistake.
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise InvalidDraft(f"{name} is not a number")
    if isinstance(value, float) and not value.is_integer():
        raise InvalidDraft(f"{name} is not a whole number of euros")
    amount = int(value)
    if not 0 <= amount <= MAX_EUR:
        raise InvalidDraft(f"{name} is outside the range of the register's estimates")
    return amount


def parse_risk_scenario(answer: str) -> RiskScenario:
    """The model's answer as a checked scenario, or InvalidDraft: a half-filled or inconsistent proposal is refused whole."""
    text = answer.strip()
    fence = "```"
    if len(text) >= 2 * len(fence) and text.startswith(fence) and text.endswith(fence):
        text = text[len(fence) : -len(fence)]
        if text[:4].lower() == "json":
            text = text[4:]
    try:
        document = json.loads(text)
    except ValueError:
        raise InvalidDraft("the answer is not JSON") from None
    if not isinstance(document, dict):
        raise InvalidDraft("the answer is not a JSON object")
    scenario, mitigation = document.get("scenario"), document.get("mitigation")
    if not isinstance(scenario, str) or not scenario.strip() or len(scenario) > MAX_SCENARIO_CHARS:
        raise InvalidDraft("the scenario is missing or too long")
    if not isinstance(mitigation, str) or not MIN_MITIGATION_CHARS <= len(mitigation.strip()) <= MAX_MITIGATION_CHARS:
        raise InvalidDraft("the mitigation is missing or has an unusable length")
    low = _whole_euros(document.get("impactMinEur"), "impactMinEur")
    high = _whole_euros(document.get("impactMaxEur"), "impactMaxEur")
    if low > high:
        raise InvalidDraft("impactMinEur is above impactMaxEur")
    cost = _whole_euros(document.get("mitigationCostEur"), "mitigationCostEur")
    return RiskScenario(
        scenario=scenario.strip(),
        impact_min_eur=low,
        impact_max_eur=high,
        mitigation=mitigation.strip(),
        mitigation_cost_eur=cost,
    )


def _euros(amount: int) -> str:
    return f"{amount:,}".replace(",", " ") + " €"


def render_text(scenario: RiskScenario) -> str:
    """The plain-text reading of the proposal, for consumers that read only AiDraft.text."""
    return (
        f"Cenário: {scenario.scenario}\n\n"
        f"Impacto estimado: entre {_euros(scenario.impact_min_eur)} e {_euros(scenario.impact_max_eur)}.\n\n"
        f"Mitigação sugerida: {scenario.mitigation}\n"
        f"Custo estimado da mitigação: {_euros(scenario.mitigation_cost_eur)}."
    )
