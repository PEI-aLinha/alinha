#!/usr/bin/env bash
# Validates every framework catalogue against its JSON Schema (contracts/frameworks/).
# Needs check-jsonschema (brew install check-jsonschema / pipx install check-jsonschema).
set -euo pipefail
cd "$(dirname "$0")/.."

shopt -s nullglob
catalogues=(frameworks/*/v*/catalogue.yaml)

if [[ ${#catalogues[@]} -eq 0 ]]; then
  echo "No catalogues to validate."
  exit 0
fi

<<<<<<< HEAD
# A catalogue with a top-level `levels:` is in the v2 format (ADR 0007); the others are v1 — but only a released v1
# may omit the scale. The runtime loader refuses any other, and the v1 schema would happily accept a v2 file that
# forgot the key, so the same rule is enforced here.
released=" $(grep -v '^#' frameworks/RELEASES 2>/dev/null | tr -d ' \t\r' | tr '\n' ' ' || true) "
=======
# A catalogue with a top-level `levels:` is in the v2 format (ADR 0008); the others are v1.
>>>>>>> 842c96fb (fix(core): tenant consultant, 4/7 NIFs redacted, rejection as not answered)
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
