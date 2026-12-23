#!/usr/bin/env bash
# Compiles every pipeline of this repository with the real PipelineK runtime.
#
#     tools/validate-pipelines.sh            # uses `pipelinek` from PATH
#     PIPELINEK_BIN=/path/to/pipelinek tools/validate-pipelines.sh
#
# `pipelinek validate` compiles the script and evaluates its body; it starts no step and builds
# no plan, so a structural mistake (a stage that mixes a parallel body with steps) is only found
# when the plan is built, that is, by running the pipeline. This script is the cheap gate: it says
# the script compiles against the DSL of the installed runtime, and nothing more.
#
# The canonical pipelines declare their parameters and read them with the typed read of the
# plan, so they need an engine that carries it (the one of `main`, not the released 0.109.0):
# point PIPELINEK_BIN at it.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
python3 -I "$ROOT/tools/check-petclinic-source.py"
python3 -I "$ROOT/tools/check-canonical-catalog.py" check
python3 -I "$ROOT/tools/toolchain-pins.py" check
python3 -I "$ROOT/tools/check-declared-parameters.py" check
PIPELINEK="${PIPELINEK_BIN:-pipelinek}"
command -v "$PIPELINEK" >/dev/null 2>&1 || { echo "pipelinek is not on PATH (set PIPELINEK_BIN)" >&2; exit 2; }

failures=0
for script in "$ROOT"/pipelines/*.pipeline.kts; do
    name="$(basename "$script")"
    if output="$("$PIPELINEK" validate "$script" 2>&1)" && grep -q "VALIDATION SUCCESSFUL" <<<"$output"; then
        printf 'PASS  %s\n' "$name"
    else
        printf 'FAIL  %s\n' "$name"
        printf '%s\n' "$output" | tail -15 | sed 's/^/      /'
        failures=$((failures + 1))
    fi
done
echo "validated $(ls "$ROOT"/pipelines/*.pipeline.kts | wc -l) pipeline(s), $failures failure(s)"
[[ "$failures" -eq 0 ]]
