#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-turbo: measure the uplc-turbo benchmark subset on two named bases and write
# OUT_DIR/uplc-turbo.as-shipped.json and OUT_DIR/uplc-turbo.current-thread.json, and the run's
# uplc-turbo.diagnostics.json to OUT_DIR/../ndc-details/ (the diagnostics are not a pragma report, so
# OUT_DIR holds only the two reports; the test writes them to plutus-uplc/build/reports/ndc-details/).
# There is deliberately NO OUT_DIR/uplc-turbo.json: the report format cannot say which basis a file
# holds (as-shipped = the public entries with their DeepStack thread per decode and per evaluation;
# current-thread = the same code without that wrapper, which production never runs), so an
# unqualified file could be published with either figure. The owner picks the basis (Q6); until
# then neither file is published, and a stale unqualified uplc-turbo.json is removed here.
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
ndc_zstd_bin() {
  local bin
  if command -v zstd >/dev/null 2>&1; then
    command -v zstd
  else
    bin=$(cd "$ndc_repo" && nix develop -c sh -c 'command -v zstd' 2>/dev/null | tail -1)
    [ -x "$bin" ] || ndc_die "uplc-turbo: no zstd on PATH or in the dev shell"
    printf '%s\n' "$bin"
  fi
}

ndc_zstd() {
  "$(ndc_zstd_bin)" "$@"
}

extract_subset() {
  [ -f "$ref" ] || ndc_die "uplc-turbo: no reference report at $ref; run \`make ndc-fetch\`"
  [ -f "$cache/turbo/turbo.tar.zst" ] || ndc_die "uplc-turbo: no turbo corpus; run \`make ndc-fetch\`"
  local tmp zbin; tmp=$(mktemp); zbin=$(ndc_zstd_bin)
  # shellcheck disable=SC2064
  trap "rm -f '$tmp'" RETURN
  "$zbin" -dc "$ref" > "$tmp"
  PATH="$(dirname "$zbin"):$PATH" python3 -I "$(dirname "${BASH_SOURCE[0]}")/turbo_subset.py" \
    "$cache/turbo/turbo.tar.zst" "$(cat "$cache/turbo/.verified-sha256")" "$tmp" "$subset"
}

# check_report REPORT: exactly the subset's ids, each once, no more.
check_report() {
  python3 -I - "$1" "$subset/ids.tsv" <<'PY'
import json, sys
report = json.load(open(sys.argv[1], encoding="utf-8"))
ids = [line.split("\t")[0] for line in open(sys.argv[2], encoding="utf-8") if line.strip()]
got = [b["bench"] for b in report.get("benchmarks", [])]
if len(ids) != 3997:
    sys.exit(f"ndc: uplc-turbo: the subset holds {len(ids)} ids, expected the reference's 3997")
if sorted(got) != sorted(ids):
    sys.exit(f"ndc: uplc-turbo: report holds {len(got)} benchmarks, not exactly the subset's {len(ids)} ids")
ok = sum(1 for b in report["benchmarks"] if "error" not in b)
print(f"ndc: uplc-turbo: {sys.argv[1]}: {len(got)} benchmarks, {ok} measured, {len(got) - ok} with an error row")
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
# ndc_run_report copies one report (it also checks the JUnit evidence) and writes the provenance
# sidecars of BOTH bases into OUT_DIR/../ndc-details (lib.sh treats uplc-turbo.current-thread.json beside
# uplc-turbo.as-shipped.json as a same-run sibling); the second basis and the diagnostics are copied
# here. Both bases come from the same test run, so they share generated_at.
built=$ndc_repo/plutus-uplc/build/reports/ndc
built_details=$ndc_repo/plutus-uplc/build/reports/ndc-details
details=$out/../ndc-details
# Before a real run only this run's own outputs are removed: the two reports and the diagnostics. Other
# files under ndc-details (for example uplc-turbo.probe.json, written by the turbo probe, and the
# provenance sidecars lib.sh manages itself) are not this run's to delete.
[ "${NDC_SKIP_GRADLE:-0}" = 1 ] || rm -f "$built"/uplc-turbo*.json "$built_details/uplc-turbo.diagnostics.json"
ndc_run_report plutus-uplc ndcTurboReport uplc-turbo.as-shipped "$out" "${NDC_TURBO_TIMEOUT:-14400}"
[ -s "$built/uplc-turbo.current-thread.json" ] || ndc_die "uplc-turbo: no uplc-turbo.current-thread.json at $built"
cp "$built/uplc-turbo.current-thread.json" "$out/uplc-turbo.current-thread.json"
[ -s "$built_details/uplc-turbo.diagnostics.json" ] \
  || ndc_die "uplc-turbo: no uplc-turbo.diagnostics.json at $built_details"
mkdir -p "$details"
cp "$built_details/uplc-turbo.diagnostics.json" "$details/uplc-turbo.diagnostics.json"
# OUT_DIR holds only the two reports: remove an unqualified report, an old public-entries report and
# a diagnostics file left in OUT_DIR by the earlier layout.
rm -f "$out/uplc-turbo.json" "$out/uplc-turbo.public-entries.json" "$out/uplc-turbo.diagnostics.json"
check_report "$out/uplc-turbo.as-shipped.json"
check_report "$out/uplc-turbo.current-thread.json"
echo "ndc: uplc-turbo: two named bases written; neither is published until the owner picks one (Q6)"
# The three files must come from one run (the diagnostics carry the reports' generated_at).
python3 -I - "$out" "$details" <<'PY'
import json, sys
d, dd = sys.argv[1], sys.argv[2]
stamps = {f: json.load(open(f"{p}/{f}", encoding="utf-8"))["generated_at"]
          for p, f in ((d, "uplc-turbo.as-shipped.json"), (d, "uplc-turbo.current-thread.json"),
                       (dd, "uplc-turbo.diagnostics.json"))}
if len(set(stamps.values())) != 1:
    sys.exit(f"ndc: uplc-turbo: the reports are from different runs: {stamps}")
PY
