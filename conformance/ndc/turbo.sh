#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-turbo: measure the uplc-turbo benchmark subset and write OUT_DIR/uplc-turbo.json.
# Offline, opt-in, bounded by NDC_TURBO_TIMEOUT seconds (default 14400).
#   turbo.sh OUT_DIR
#   turbo.sh --extract-only      prepare .cache/ndc/turbo/subset (idempotent) and stop, so it can be
#                                synced to a build host with `remote-gradle.sh ... --cache ndc/turbo/subset`
#
# The subset is exactly the 10,000 benchmark ids of the scenario's reference report
# (scenarios/uplc-turbo/preview/cardano-node.json.zst), never more: a bigger report would inflate
# every node's denominator. With NDC_SKIP_GRADLE=1 the Gradle run is skipped (done elsewhere, e.g.
# on aarch64-darwin-1, results copied back) and only the report is collected and checked.
set -euo pipefail
# shellcheck source=conformance/ndc/lib.sh
. "$(dirname "$0")/lib.sh"

cache=${NDC_CACHE_DIR:-$ndc_repo/.cache/ndc}
subset=$cache/turbo/subset
ref=$cache/pragma/scenarios/uplc-turbo/preview/cardano-node.json.zst

# The reference report is zstd-compressed; use the dev shell's zstd when none is on PATH. The dev
# shell prints a banner on stdout, so resolve the binary's path (last line) instead of piping through it.
ndc_zstd() {
  local bin
  if command -v zstd >/dev/null 2>&1; then
    bin=zstd
  else
    bin=$(cd "$ndc_repo" && nix develop -c sh -c 'command -v zstd' 2>/dev/null | tail -1)
    [ -x "$bin" ] || ndc_die "uplc-turbo: no zstd on PATH or in the dev shell"
  fi
  "$bin" "$@"
}

extract_subset() {
  [ -f "$ref" ] || ndc_die "uplc-turbo: no reference report at $ref; run \`make ndc-fetch\`"
  [ -f "$cache/turbo/turbo.tar.xz" ] || ndc_die "uplc-turbo: no turbo corpus; run \`make ndc-fetch\`"
  local tmp; tmp=$(mktemp)
  # shellcheck disable=SC2064
  trap "rm -f '$tmp'" RETURN
  ndc_zstd -dc "$ref" > "$tmp"
  python3 -I "$(dirname "${BASH_SOURCE[0]}")/turbo_subset.py" \
    "$cache/turbo/turbo.tar.xz" "$(cat "$cache/turbo/.verified-sha256")" "$tmp" "$subset"
}

# check_report REPORT: exactly the subset's ids, each once, no more.
check_report() {
  python3 -I - "$1" "$subset/ids.tsv" <<'PY'
import json, sys
report = json.load(open(sys.argv[1], encoding="utf-8"))
ids = [line.split("\t")[0] for line in open(sys.argv[2], encoding="utf-8") if line.strip()]
got = [b["bench"] for b in report.get("benchmarks", [])]
if len(ids) != 10000:
    sys.exit(f"ndc: uplc-turbo: the subset holds {len(ids)} ids, expected the reference's 10000")
if sorted(got) != sorted(ids):
    sys.exit(f"ndc: uplc-turbo: report holds {len(got)} benchmarks, not exactly the subset's {len(ids)} ids")
ok = sum(1 for b in report["benchmarks"] if "error" not in b)
print(f"ndc: uplc-turbo: {len(got)} benchmarks, {ok} measured, {len(got) - ok} with an error row")
PY
}

if [ "${1:-}" = "--extract-only" ]; then
  extract_subset
  exit 0
fi

out=${1:?out dir (or --extract-only)}
if [ "${NDC_SKIP_GRADLE:-0}" != 1 ]; then
  extract_subset
fi
[ -s "$subset/ids.tsv" ] || ndc_die "uplc-turbo: no subset at $subset; run \`conformance/ndc/turbo.sh --extract-only\`"
ndc_run_report plutus-uplc ndcTurboReport uplc-turbo "$out" "${NDC_TURBO_TIMEOUT:-14400}"
check_report "$out/uplc-turbo.json"
