#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
#
# make ndc-preview: build a LOCAL pragma site preview with bean included, offline.
#
#   preview.sh <reports-dir> <preview-dir>
#
# 1. copies the verified pragma cache (.cache/ndc/pragma, without .git) to <preview-dir>/site-src
#    (fresh each run; a preview dir this script did not create is never deleted);
# 2. adds nodes/cardano-bean/ from conformance/ndc/site/ and copies each <reports-dir>/<scenario-id>.json
#    (also .json.zst/.gz) to scenarios/<scenario-id>/preview/cardano-bean.json[.zst/.gz], after
#    validating them against the pinned schemas;
# 3. removes every other node whose metadata declares a report source that has no local preview file
#    (build.py would download it); see "Why nodes are removed" below;
# 4. runs `python3 scripts/build.py --preview` inside the copy with all network entry points blocked
#    (offline_run.py) and fails if anything tried to connect;
# 5. prints bean's per-scenario and overall score from the generated _site/catalog.json and writes
#    them to <preview-dir>/bean-scores.json.
#
# Nothing is published and nothing outside <preview-dir> is written.
#
# Why nodes are removed (Dingo). The suite's metadata gives Dingo a `github_releases` source for every
# scenario and ships no preview report for it, so `build.py --preview` would download its reports from
# GitHub. Only `make ndc-fetch` may touch the network (pragma, amaru and the r2rationality dataset
# only), so Dingo is removed from the COPY, only to stay offline.
#
# What that changes, per scenario:
#  * Denominators: unchanged. Each scenario's denominator is the largest total any node reports (the
#    number of fixture definitions for ledger-rules), and Dingo never reports a larger one. Checked
#    against the site build kept in bean-agent-work/claude/ndc-work/ (catalog.json, site-*.json,
#    2026-10-17, Dingo from its GitHub releases): Dingo's totals are cbor-decoding 9200, ledger-rules 277,
#    uplc-conformance 1059, uplc-turbo 500; the remaining reference nodes report 9200, 277, 1059 and
#    10000. So the maximum is the same with or without Dingo. (amaru has no ledger-rules,
#    uplc-conformance or uplc-turbo release asset there, but its preview reports in the pinned suite do.)
#  * cbor-decoding, ledger-rules, uplc-conformance numerators: unchanged (scored from bean's own report).
#  * uplc-turbo numerator: NOT guaranteed unchanged. build.py fails a benchmark for a node that is an
#    outlier in a cross-node majority vote over budget_cpu/budget_mem (turbo_budget_analysis: the value
#    held by more than half of the nodes that report it wins; on a tie only cardano-node counts as
#    agreeing). Dingo's turbo report would be one more voter, so without it a benchmark where bean
#    agrees with one reference node and Dingo would have sided with the other moves from a 2-2 tie
#    (bean an outlier) to a 2-1 majority (bean agrees). The preview can therefore show a HIGHER turbo
#    numerator than the real site, never a lower one. bean-scores.json records the vote
#    (turbo_budget_vote: voters, total disagreements, bean's outlier count) so a turbo result can say
#    how many of bean's failures came from the vote and that Dingo did not take part.
#
# NDC_PREVIEW_KEEP_NODES=1 skips the removal (self-test only: the build must then fail on the download).
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
die() { echo "ndc-preview: $*" >&2; exit 1; }

[ $# -eq 2 ] || die "usage: preview.sh <reports-dir> <preview-dir>"
reports=$1
[ -d "$reports" ] || die "no reports directory $reports; run \`make ndc-reports\`"
reports=$(cd "$reports" && pwd)
mkdir -p "$2"
preview=$(cd "$2" && pwd)

cache=${NDC_CACHE_DIR:-$repo/.cache/ndc}
pragma=$cache/pragma
NDC_SKIP_TURBO=1 "$here/fetch.sh" --verify >/dev/null

# The preview dir is wiped each run, so it must be empty or one this script created, and never the
# repository, the cache, $HOME or any directory that contains one of them (compared as physical paths).
marker=.ndc-preview-dir
phys() { (cd "$1" 2>/dev/null && pwd -P) || printf '%s' "$1"; }
# self_or_ancestor CANDIDATE TARGET: CANDIDATE is TARGET or a directory above it.
self_or_ancestor() {
  local c=${1%/} t=${2%/}
  [ -z "$c" ] && return 0 # "/" contains everything
  [ "$t" = "$c" ] && return 0
  case "$t" in "$c"/*) return 0 ;; esac
  return 1
}
preview_p=$(phys "$preview")
for protected in "$repo" "$cache" "$pragma" "${HOME:-}"; do
  [ -n "$protected" ] || continue
  if self_or_ancestor "$preview_p" "$(phys "$protected")"; then
    die "refusing to use $preview as a preview directory: it is or contains $protected"
  fi
done
if [ ! -f "$preview/$marker" ] && [ -n "$(ls -A "$preview")" ]; then
  die "refusing to replace $preview: not empty and holds no $marker, so this script did not create it"
fi
find "$preview" -mindepth 1 -maxdepth 1 -exec rm -rf {} +
: > "$preview/$marker"

src=$preview/site-src
mkdir -p "$src"
# The verified cache without its git metadata (.verified-commit is a fetch.sh marker).
tar -C "$pragma" --exclude=./.git --exclude=./.verified-commit -cf - . | tar -C "$src" -xf -
mkdir -p "$src/nodes/cardano-bean"
cp "$here/site/metadata.json" "$here/site/README.md" "$here/site/logo.svg" "$src/nodes/cardano-bean/"

# Bean's reports -> scenarios/<id>/preview/cardano-bean.json[.zst|.gz|.gzip]
found=()
for dir in "$src"/scenarios/*/; do
  id=$(basename "$dir")
  [ -f "$dir/scenario.json" ] || continue
  hit=
  for suffix in "" .zst .gz .gzip; do
    if [ -f "$reports/$id.json$suffix" ]; then
      mkdir -p "$dir/preview"
      cp "$reports/$id.json$suffix" "$dir/preview/cardano-bean.json$suffix"
      found+=("$reports/$id.json$suffix"); hit=1; break
    fi
  done
  [ -n "$hit" ] || echo "ndc-preview: no bean report for $id (bean shows as unavailable there)"
done
[ ${#found[@]} -gt 0 ] || die "no bean report found in $reports; run \`make ndc-reports\`"
python3 "$here/validate.py" --schemas "$src/scenarios" "${found[@]}" || die "a bean report is invalid; not building a preview"

# Drop every other node that build.py would have to download (see the header).
[ -n "${NDC_PREVIEW_KEEP_NODES:-}" ] || python3 - "$src" <<'PY'
import json, os, shutil, sys
src = sys.argv[1]
suffixes = ("", ".zst", ".gz", ".gzip")
for node in sorted(os.listdir(os.path.join(src, "nodes"))):
    meta = os.path.join(src, "nodes", node, "metadata.json")
    if not os.path.isfile(meta):
        continue
    declared = json.load(open(meta)).get("reports", {})
    missing = [sid for sid in sorted(declared)
               if not any(os.path.isfile(os.path.join(src, "scenarios", sid, "preview", node + ".json" + s))
                          for s in suffixes)]
    if missing:
        shutil.rmtree(os.path.join(src, "nodes", node))
        print("ndc-preview: removed node %s: metadata declares a download source for %s but there is no local "
              "preview report, and the build must stay offline" % (node, ", ".join(missing)))
PY

# Build with the network blocked; build.py swallows per-node exceptions, so offline_run.py logs attempts.
attempts=$preview/network-attempts.log
rm -f "$attempts"
echo "ndc-preview: building the site offline in $src"
( cd "$src" && python3 "$here/offline_run.py" "$attempts" scripts/build.py --preview ) \
  || die "site build failed or tried to use the network (see above)"

python3 - "$src" "$preview" <<'PY'
import json, os, sys
src, preview = sys.argv[1:3]
catalog = json.load(open(os.path.join(src, "_site", "catalog.json")))
bean = next((n for n in catalog["nodes"] if n["id"] == "cardano-bean"), None)
if bean is None:
    sys.exit("ndc-preview: bean is missing from _site/catalog.json")
rows = []
for s in bean["scenario_scores"]:
    # build.py's denominator is the largest total any node reports (len(definitions) for ledger-rules).
    denom = max(n_s["total"] for n in catalog["nodes"] for n_s in n["scenario_scores"] if n_s["id"] == s["id"])
    err = None
    data = json.load(open(os.path.join(src, "_site", "scenarios", s["id"], "data.json")))
    for entry in data["nodes"]:
        if entry["id"] == "cardano-bean":
            err = entry.get("error")
    rows.append({"id": s["id"], "passed": s["passed"], "total": s["total"], "denominator": denom,
                 "percentage": s["percentage"], "configured": s["configured"], "error": err})
# The uplc-turbo budget vote (see the header): who voted, and how often bean was the outlier.
turbo = json.load(open(os.path.join(src, "_site", "scenarios", "uplc-turbo", "data.json")))
dis = turbo.get("turbo_disagreements", {})
voters = sorted(dis.get("by_node", {}))  # by_node holds exactly the nodes that have a turbo report
vote = {"voters": voters, "budget_disagreements_total": dis.get("total", 0),
        "budget_outlier_count_for_bean": dis.get("by_node", {}).get("cardano-bean", 0),
        "note": "uplc-turbo pass/fail includes a cross-node budget majority vote; nodes removed from the offline "
                "preview (dingo) did not vote, which can only raise bean's turbo numerator versus the real site"}
out = {"node": "cardano-bean", "built_at": catalog["built_at"], "overall_percentage": bean["conformance"]["percentage"],
       "scenarios": rows, "turbo_budget_vote": vote,
       "all_nodes_overall": {n["id"]: n["conformance"]["percentage"] for n in catalog["nodes"]}}
json.dump(out, open(os.path.join(preview, "bean-scores.json"), "w"), indent=2)
open(os.path.join(preview, "bean-scores.json"), "a").write("\n")
print("ndc-preview: bean scores (denominator = largest total any node reports)")
for r in rows:
    if r["configured"]:
        print("  %-17s %5d / %-5d  %6.2f%%" % (r["id"], r["passed"], r["denominator"], r["percentage"]))
    else:
        print("  %-17s unavailable (%s)" % (r["id"], r["error"] or "no report"))
print("  uplc-turbo budget vote: voters %s; %d benchmark(s) disagree; bean outlier in %d (offline preview: dingo did not vote)"
      % (", ".join(voters) or "none", vote["budget_disagreements_total"], vote["budget_outlier_count_for_bean"]))
print("  %-17s %s%%   (mean over the four scenarios; unavailable counts as 0)" % ("overall", bean["conformance"]["percentage"]))
print("ndc-preview: site in %s/_site, scores in %s/bean-scores.json" % (src, preview))
PY
