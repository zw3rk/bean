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
#    validating them against the pinned schemas. uplc-turbo is the exception: it has no unqualified
#    report, and NDC_TURBO_BASIS (as-shipped, the default and the production basis, or current-thread)
#    picks which <reports-dir>/uplc-turbo.<basis>.json becomes its preview report;
#    then checks each report's provenance (see "Provenance");
# 3. drops every per-scenario report source that has no local preview file (build.py would
#    download it), and removes the nodes left with no sources at all; see "Why nodes are removed"
#    below;
# 4. runs `python3 scripts/build.py --preview` inside the copy with all network entry points blocked
#    (offline_run.py) and fails if anything tried to connect;
# 5. prints bean's per-scenario and overall score from the generated _site/catalog.json and writes
#    them to <preview-dir>/bean-scores.json.
#
# Nothing is published and nothing outside <preview-dir> is written.
#
# Provenance (NDC-R2). Each driver wrote <reports-dir>/../ndc-details/<report>.provenance.json (lib.sh,
# provenance.py; NDC_DETAILS_DIR overrides the directory). The preview refuses a report whose
# provenance is missing, describes other bytes, records a dirty tree, or whose commit is not HEAD of the
# repository this script runs from. NDC_ALLOW_STALE=1 scores a dirty or not-HEAD report anyway and
# bean-scores.json records that and why (`stale_allowed`); a missing sidecar or one for other bytes or
# another generated_at is never waived. Each entry carries `binding`: "observed" (Gradle ran in the
# worktree that collected it) or "inferred-at-collection" (NDC_SKIP_GRADLE=1, run elsewhere; the commit
# is the local HEAD at collection, guarded by lib.sh's mtime scan of every module's sources). bean-scores.json lists, per scenario, the source file, commit, dirty
# flag and generated_at.
#
# uplc-turbo basis (NDC-R1). The report format cannot say how the figures were measured, so there are
# two named reports and the scores file always says which one it used and where the other is:
# "uplc-turbo measured on <basis>; the other basis is <file>; never quote the current-thread score alone".
#
# Why nodes are removed (Dingo). The suite's metadata gives Dingo a `github_releases` source for every
# scenario and ships no preview report for it, so `build.py --preview` would download its reports from
# GitHub. Only `make ndc-fetch` may touch the network (pragma, amaru and the r2rationality dataset
# only), so a source with no local preview file is dropped from the COPY — per scenario, so a node
# keeps the scenarios it can prove offline (amaru keeps uplc-turbo) — and a node left with no sources
# at all (Dingo, yano) is removed, only to stay offline.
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
turbo_basis=${NDC_TURBO_BASIS:-as-shipped}
case "$turbo_basis" in
  as-shipped|current-thread) ;;
  *) die "NDC_TURBO_BASIS must be as-shipped or current-thread, not '$turbo_basis'" ;;
esac
[ -d "$reports" ] || die "no reports directory $reports; run \`make ndc-reports\`"
reports=$(cd "$reports" && pwd)
mkdir -p "$2"
preview=$(cd "$2" && pwd)
details=${NDC_DETAILS_DIR:-$(dirname "$reports")/ndc-details}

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

# Bean's reports -> scenarios/<id>/preview/cardano-bean.json[.zst|.gz|.gzip]. First collect them, then
# validate and provenance-check the ORIGINALS, then copy and compare the copies byte for byte: the
# file that is scored is the file that was checked.
found=()
dests=()
turbo_used=
for dir in "$src"/scenarios/*/; do
  id=$(basename "$dir")
  [ -f "$dir/scenario.json" ] || continue
  name=$id
  if [ "$id" = uplc-turbo ]; then
    for suffix in "" .zst .gz .gzip; do
      [ ! -e "$reports/uplc-turbo.json$suffix" ] \
        || die "$reports/uplc-turbo.json$suffix is an unqualified turbo report (no basis); rerun \`make ndc-turbo\`"
    done
    name=uplc-turbo.$turbo_basis
  fi
  hit=
  for suffix in "" .zst .gz .gzip; do
    if [ -f "$reports/$name.json$suffix" ]; then
      found+=("$reports/$name.json$suffix"); dests+=("$dir/preview/cardano-bean.json$suffix"); hit=1; break
    fi
  done
  [ -z "$hit" ] || [ "$id" != uplc-turbo ] || turbo_used=$turbo_basis
  [ -n "$hit" ] || echo "ndc-preview: no bean report for $name (bean shows as unavailable there)"
done
[ ${#found[@]} -gt 0 ] || die "no bean report found in $reports; run \`make ndc-reports\`"
python3 "$here/validate.py" --schemas "$src/scenarios" "${found[@]}" || die "a bean report is invalid; not building a preview"

# Provenance: the reports must come from a clean build of this repository's HEAD (or NDC_ALLOW_STALE=1).
head=$(git -C "$repo" rev-parse HEAD 2>/dev/null || echo unknown)
allow=()
[ "${NDC_ALLOW_STALE:-0}" != 1 ] || allow=(--allow-stale)
python3 -I "$here/provenance.py" check --repo "$repo" --details "$details" "${allow[@]+"${allow[@]}"}" \
  --out "$preview/provenance.json" "${found[@]}" || die "provenance check failed; not building a preview"

for i in "${!found[@]}"; do
  mkdir -p "$(dirname "${dests[$i]}")"
  cp "${found[$i]}" "${dests[$i]}"
  cmp -s "${found[$i]}" "${dests[$i]}" || die "${found[$i]} changed while the preview was being prepared; rerun"
done

# Drop every other node that build.py would have to download (see the header), and seed build_common's
# .cache for any offline cbor-decoding v2 dataset_commit metadata lookups.
python3 - "$src" "$repo/.cache/cbor-dataset" "${NDC_PREVIEW_KEEP_NODES:-}" "$repo" <<'PY'
import hashlib, json, os, re, shutil, sys
src, cbor_cache, keep_nodes, repo = sys.argv[1:5]
suffixes = ("", ".zst", ".gz", ".gzip")
for node in sorted(os.listdir(os.path.join(src, "nodes"))):
    meta = os.path.join(src, "nodes", node, "metadata.json")
    if not os.path.isfile(meta):
        continue
    declared = json.load(open(meta)).get("reports", {})
    # If a node's metadata maps a scenario to a single era (e.g. amaru -> {"conway": ...}) while its
    # preview file is still named <node>.json*, link <node>-<era>.json* so --preview finds it offline.
    for sid, source in declared.items():
        if isinstance(source, dict) and "github_releases" not in source and len(source) == 1:
            era = next(iter(source))
            pdir = os.path.join(src, "scenarios", sid, "preview")
            if not any(os.path.isfile(os.path.join(pdir, "%s-%s.json%s" % (node, era, s))) for s in suffixes):
                for s in suffixes:
                    base = os.path.join(pdir, "%s.json%s" % (node, s))
                    if os.path.isfile(base):
                        shutil.copy(base, os.path.join(pdir, "%s-%s.json%s" % (node, era, s)))
                        break
    if keep_nodes:
        continue
    # Drop the per-scenario sources that have no local preview file: build.py --preview would
    # download them. Era-split sources keep the eras that do (a lone <node>.json still feeds the
    # sourceless fallback). A node left with no sources at all is removed from the copy.
    missing = []
    for sid in sorted(declared):
        source = declared[sid]
        if isinstance(source, dict) and "github_releases" not in source:
            keep = {era: url for era, url in source.items()
                    if any(os.path.isfile(os.path.join(src, "scenarios", sid, "preview",
                                                       "%s-%s.json%s" % (node, era, s)))
                           for s in suffixes)}
            if keep:
                declared[sid] = keep
            else:
                del declared[sid]
                missing.append(sid)
        elif not any(os.path.isfile(os.path.join(src, "scenarios", sid, "preview", node + ".json" + s))
                     for s in suffixes):
            del declared[sid]
            missing.append(sid)
    if declared != json.load(open(meta)).get("reports", {}):
        doc = json.load(open(meta))
        doc["reports"] = declared
        json.dump(doc, open(meta, "w"), indent=2)
        open(meta, "a").write("\n")
    if missing and not declared:
        shutil.rmtree(os.path.join(src, "nodes", node))
        print("ndc-preview: removed node %s: metadata declares a download source for %s but there is no local "
              "preview report, and the build must stay offline" % (node, ", ".join(missing)))
    elif missing:
        print("ndc-preview: node %s keeps only %s: no local preview report for %s, and the build must stay offline"
              % (node, ", ".join(sorted(declared)), ", ".join(missing)))

# Seed build_common.CACHE (src/.cache) for the dataset_change and ledger_commit lookups so the
# reports build 100% offline: scenarios/cbor-decoding/build.py's (r2rationality/cardano-cbor-dataset)
# and scenarios/ledger-rules/build.py's (pragma-org/amaru). Each seeded answer reports the newest
# dataset change the preview knows — the newest dataset_commit across the scenario's preview
# reports — so a report is never marked Outdated for a change that is only newer online.
cache_dir = os.path.join(src, ".cache")
os.makedirs(cache_dir, exist_ok=True)
dockerfile = b""
df_path = os.path.join(cbor_cache, "Dockerfile")
if os.path.isfile(df_path):
    dockerfile = open(df_path, "rb").read()
cbor_prev = os.path.join(src, "scenarios", "cbor-decoding", "preview")
commits = set()
if os.path.isdir(cbor_prev):
    for fn in os.listdir(cbor_prev):
        if fn.endswith(".json"):
            try:
                dc = json.load(open(os.path.join(cbor_prev, fn))).get("dataset_commit")
                if dc:
                    commits.add(dc)
            except Exception:
                pass
repo_slug = "r2rationality/cardano-cbor-dataset"
for era in ("conway", "dijkstra"):
    for c in sorted(commits):
        for url in (
            "https://api.github.com/repos/%s/commits?path=dataset/%s&per_page=1" % (repo_slug, era),
            "https://api.github.com/repos/%s/commits?path=dataset/%s&per_page=1&sha=%s" % (repo_slug, era, c),
        ):
            h = hashlib.sha256(url.encode()).hexdigest()
            with open(os.path.join(cache_dir, h), "wb") as f:
                f.write(json.dumps([{"sha": c}]).encode())
        raw_url = "https://raw.githubusercontent.com/%s/%s/Dockerfile" % (repo_slug, c)
        h = hashlib.sha256(raw_url.encode()).hexdigest()
        with open(os.path.join(cache_dir, h), "wb") as f:
            f.write(dockerfile)
# scenarios/ledger-rules/build.py asks GitHub for the latest amaru commit that changed the
# scenario corpus (bare) and for the change reachable from each preview report's dataset_commit.
# Since 13bb269 the suite ships no local amaru preview report, so without a seed the offline
# build would reach for the network here. Answer every query with the newest change the preview
# knows: a bare lookup returns the newest preview commit, a sha-qualified one its own commit.
rules_prev = os.path.join(src, "scenarios", "ledger-rules", "preview")
rules_commits = set()
if os.path.isdir(rules_prev):
    for fn in os.listdir(rules_prev):
        if fn.endswith(".json"):
            try:
                dc = json.load(open(os.path.join(rules_prev, fn))).get("dataset_commit")
                if dc:
                    rules_commits.add(dc)
            except Exception:
                pass
amaru_slug = "pragma-org/amaru"
amaru_path = "crates/amaru-ledger/tests/data/transaction/scenarios"
if not rules_commits:
    # No preview report names a dataset (synthetic reports only): the recorded corpus pin is the
    # newest change this repository knows, so the bare lookup still builds offline. Reports without
    # a dataset_commit are outdated with or without it.
    try:
        pins = open(os.path.join(repo, "conformance", "ndc", "pins.env")).read()
        rules_commits.add(re.search(r"^AMARU_SCENARIOS_PIN=([0-9a-f]{40})", pins, re.M).group(1))
    except Exception:
        pass
if rules_commits:
    bare = "https://api.github.com/repos/%s/commits?path=%s&per_page=1" % (amaru_slug, amaru_path)
    answers = {bare: sorted(rules_commits)[-1]}
    for c in sorted(rules_commits):
        answers["%s&sha=%s" % (bare, c)] = c
    for url, sha in answers.items():
        h = hashlib.sha256(url.encode()).hexdigest()
        with open(os.path.join(cache_dir, h), "wb") as f:
            f.write(json.dumps([{"sha": sha}]).encode())
PY

# Build with the network blocked; build.py swallows per-node exceptions, so offline_run.py logs attempts.
attempts=$preview/network-attempts.log
rm -f "$attempts"
echo "ndc-preview: building the site offline in $src"
( cd "$src" && python3 "$here/offline_run.py" "$attempts" scripts/build.py --preview ) \
  || die "site build failed or tried to use the network (see above)"

python3 - "$src" "$preview" "$turbo_used" "$turbo_basis" "$head" "${NDC_ALLOW_STALE:-0}" <<'PY'
import json, os, sys
src, preview, turbo_used, turbo_basis, head, allow_stale = sys.argv[1:7]
catalog = json.load(open(os.path.join(src, "_site", "catalog.json")))
bean = next((n for n in catalog["nodes"] if n["id"] == "cardano-bean"), None)
if bean is None:
    sys.exit("ndc-preview: bean is missing from _site/catalog.json")
provenance = json.load(open(os.path.join(preview, "provenance.json")))
rows = []
for s in bean["scenario_scores"]:
    # build.py's denominator is the largest total any node reports (len(definitions) for ledger-rules).
    denom = max(n_s["total"] for n in catalog["nodes"] for n_s in n["scenario_scores"] if n_s["id"] == s["id"])
    err = None
    data = json.load(open(os.path.join(src, "_site", "scenarios", s["id"], "data.json")))
    for entry in data["nodes"]:
        if entry["id"] == "cardano-bean":
            err = entry.get("error")
    # The provenance entry of the report that fed this scenario (<id>.json* or <id>.<basis>.json*).
    source = next((e for n, e in provenance.items() if n.startswith(s["id"] + ".")), None)
    rows.append({"id": s["id"], "passed": s["passed"], "total": s["total"], "denominator": denom,
                 "percentage": 100 * s["ratio"] if s["ratio"] is not None else 0.0,
                 "configured": s["configured"], "error": err, "source": source})
# The uplc-turbo budget vote (see the header): who voted, and how often bean was the outlier.
turbo = json.load(open(os.path.join(src, "_site", "scenarios", "uplc-turbo", "data.json")))
dis = turbo.get("turbo_disagreements", {})
voters = sorted(dis.get("by_node", {}))  # by_node holds exactly the nodes that have a turbo report
vote = {"voters": voters, "budget_disagreements_total": dis.get("total", 0),
        "budget_outlier_count_for_bean": dis.get("by_node", {}).get("cardano-bean", 0),
        "note": "uplc-turbo pass/fail includes a cross-node budget majority vote; nodes removed from the offline "
                "preview (no local preview report) did not vote, which can only raise bean's turbo numerator versus the real site"}
other = "current-thread" if turbo_basis == "as-shipped" else "as-shipped"
turbo_caveat = ("uplc-turbo measured on %s; the other basis is uplc-turbo.%s.json; never quote the "
                "current-thread score alone" % (turbo_used, other)) if turbo_used else None
for r in rows:
    if r["id"] == "uplc-turbo":
        r["basis"], r["caveat"] = turbo_used or None, turbo_caveat
out = {"node": "cardano-bean", "built_at": catalog["built_at"],
       "overall_percentage": 100 * bean["conformance"]["ratio"],
       "scenarios": rows, "turbo_budget_vote": vote,
       "head": head, "allow_stale": allow_stale == "1",
       "stale_allowed": {n: e["stale_allowed"] for n, e in provenance.items() if e["stale_allowed"]},
       "turbo_basis": turbo_used or None, "turbo_caveat": turbo_caveat,
       "all_nodes_overall": {n["id"]: 100 * n["conformance"]["ratio"] for n in catalog["nodes"]}}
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
if turbo_caveat:
    print("  " + turbo_caveat)
for n, e in sorted(provenance.items()):
    if e["stale_allowed"]:
        print("  NDC_ALLOW_STALE=1: %s scored despite: %s" % (n, "; ".join(e["stale_allowed"])))
print("  %-17s %s%%   (mean over the four scenarios; unavailable counts as 0)" % ("overall", 100 * bean["conformance"]["ratio"]))
print("ndc-preview: site in %s/_site, scores in %s/bean-scores.json" % (src, preview))
PY
