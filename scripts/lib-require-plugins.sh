# Sourced by the scans that read the plugins (semgrep.sh, dependency-scan.sh): an empty plugins/<kind>/<id>/ is a
# submodule that was never checked out, and the scan would pass without reading it.
require_plugins() {
  local dir empty=0
  for dir in plugins/*/*/; do
    if [ -z "$(ls -A "$dir")" ]; then
      echo "ERROR: $dir is empty: check out the submodules (git submodule update --init --recursive)" >&2
      empty=1
    fi
  done
  [ "$empty" -eq 0 ]
}
