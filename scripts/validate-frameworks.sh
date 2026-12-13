#!/usr/bin/env bash
# Validates every framework catalogue against its JSON Schema (contracts/frameworks/).
# Needs check-jsonschema (brew install check-jsonschema / pipx install check-jsonschema).
set -euo pipefail
cd "$(dirname "$0")/.."

shopt -s nullglob
catalogues=(frameworks/*/v*/catalogue.yaml)

if [[ ${#catalogues[@]} -eq 0 ]]; then
  echo "No catalogues to validate."
fi

# A catalogue with a top-level `levels:` is in the v2 format (ADR 0007); the others are v1 — but only a released v1
# may omit the scale. The runtime loader refuses any other, and the v1 schema would happily accept a v2 file that
# forgot the key, so the same rule is enforced here.
released=" $(grep -v '^#' frameworks/RELEASES 2>/dev/null | tr -d ' \t\r' | tr '\n' ' ' || true) "
v1=() v2=()
for c in "${catalogues[@]}"; do
  if grep -q '^levels:' "$c"; then
    v2+=("$c")
    continue
  fi
  id="${c#frameworks/}"; id="${id%/catalogue.yaml}"
  if [[ "$released" != *" $id "* ]]; then
    echo "error: $c has no 'levels' and $id is not in frameworks/RELEASES" >&2
    echo "       only a released v1 catalogue may omit the level scale (ADR 0007)" >&2
    exit 1
  fi
  v1+=("$c")
done
[[ ${#v1[@]} -eq 0 ]] || check-jsonschema --schemafile contracts/frameworks/catalogue.v1.schema.json "${v1[@]}"
[[ ${#v2[@]} -eq 0 ]] || check-jsonschema --schemafile contracts/frameworks/catalogue.v2.schema.json "${v2[@]}"

# Evidence maps (alinha#29): which provider check is evidence for which control of catalogue version n. Each must sit
# next to a v<n>/ folder; that its controls exist there and are technical is checked by the loader at start-up.
# Any evidence* file is checked, so a misnamed one (evidence-v1.yml) fails here, as it would stop the loader.
evidence_maps=(frameworks/*/evidence*)
for m in "${evidence_maps[@]}"; do
  if [[ ! "${m##*/}" =~ ^evidence-v[1-9][0-9]{0,8}\.yaml$ ]]; then
    echo "error: $m is not named evidence-v<n>.yaml" >&2
    exit 1
  fi
  n="${m##*/evidence-v}"; n="${n%.yaml}"
  if [[ ! -f "$(dirname "$m")/v$n/catalogue.yaml" ]]; then
    echo "error: $m points at catalogue version $n, but $(dirname "$m")/v$n/catalogue.yaml does not exist" >&2
    exit 1
  fi
done
[[ ${#evidence_maps[@]} -eq 0 ]] || check-jsonschema --schemafile contracts/frameworks/evidence-map.v1.schema.json "${evidence_maps[@]}"

# Area maps: which of the three areas (people, technology, processes) each control of catalogue version n belongs to, for
# the per-area score. Same rules as the evidence maps: next to a v<n>/ folder, any areas* file is checked. That its
# controls exist in that version and none is in two areas is checked by the loader at start-up.
area_maps=(frameworks/*/areas*)
for m in "${area_maps[@]}"; do
  if [[ ! "${m##*/}" =~ ^areas-v[1-9][0-9]{0,8}\.yaml$ ]]; then
    echo "error: $m is not named areas-v<n>.yaml" >&2
    exit 1
  fi
  n="${m##*/areas-v}"; n="${n%.yaml}"
  if [[ ! -f "$(dirname "$m")/v$n/catalogue.yaml" ]]; then
    echo "error: $m points at catalogue version $n, but $(dirname "$m")/v$n/catalogue.yaml does not exist" >&2
    exit 1
  fi
done
[[ ${#area_maps[@]} -eq 0 ]] || check-jsonschema --schemafile contracts/frameworks/areas-map.v1.schema.json "${area_maps[@]}"
