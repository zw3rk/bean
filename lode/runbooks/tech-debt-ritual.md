---
type: Runbook
title: "Runbook — the 50-commit tech-debt ritual (rule 7)"
jupyter:
  jupytext:
    formats: md,ipynb
    text_representation:
      extension: .md
      format_name: markdown
      format_version: '1.3'
      jupytext_version: 1.18.1
  kernelspec:
    display_name: Bash
    language: bash
    name: bash
---

# Runbook — the 50-commit tech-debt ritual (rule 7)

`make tech-debt-check` compares the current commit count against
`.tech-debt-baseline`. When it reports **DUE** (≥ 50 commits since the last
sweep), do a deliberate sweep before adding more features.

## Checklist

Create a dedicated worktree for the sweep (`n` = the sweep number):

```sh
n=2
repo_root=$(git rev-parse --show-toplevel)
sweep_root=$(dirname "$repo_root")/bean-tech-debt-$n
git -C "$repo_root" worktree add -b "tech-debt/$n" "$sweep_root" master
cd "$sweep_root"
```

**Dead code / TODOs** — triage every tracked Java `TODO`/`FIXME`/`XXX`/`HACK`
(including any `FIXME CLAUDE:` review notes — fix and delete them). Do not use a
hand-maintained module list: it becomes incomplete as projects are added.

```sh
git grep -nE "TODO|FIXME|XXX|HACK" -- "*.java"
```

Triage every textual hit; examples embedded in Javadoc or upstream quotations can
be false positives, but must be recorded as such rather than silently excluded.

**File size** — inventory every tracked production Java source over ~1000 lines.
Splitting a large file is normally a follow-up package, not an opportunistic ritual
edit:

```sh
git ls-files "*src/main/**/*.java" |
  while IFS= read -r file; do
    lines=$(wc -l < "$file")
    if [ "$lines" -gt 1000 ]; then
      printf "%s\t%s\n" "$lines" "$file"
    fi
  done |
  sort -nr
```

**Tests** — coverage gaps (test-pairing) and a regression test for every bug fixed
since the last sweep (rule 9):

```sh
nix develop -c make lint
```

**Dependencies** — inventory non-project production declarations, then run the
complete project-graph direction checker. `buildSrc` injects test dependencies and
`testkit` deliberately exports JUnit/jqwik to test source sets, so classify those
separately rather than reporting them as product runtime dependencies:

```sh
rg -n "^[[:space:]]*(implementation|api|compileOnly|runtimeOnly)\(" \
  --glob "build.gradle.kts" . |
  rg -v "project\("

nix develop --accept-flake-config -c make dep-direction-check
```

**Docs** — reconcile `lode/` with reality; close resolved `OPEN:` items; review ADRs
for anything now superseded:

```sh
nix develop -c make docs-check
```

**Performance** — distinguish harness correctness from a measured regression.
These deterministic, offline commands verify the comparison/JFR-analysis harnesses;
they do **not** measure the current code's throughput, RSS, or heap:

```sh
nix develop --accept-flake-config -c bash scripts/test/bench-compare-test.sh
nix develop --accept-flake-config -c bash scripts/test/perf-diff-test.sh
nix develop --accept-flake-config -c gradle :benchmark:test --max-workers=1 --console=plain
```

An actual offline replay regression requires a same-host committed baseline plus
the exact corpus and snapshot that produced it:

```sh
nix develop --accept-flake-config -c make bench-replay \
  CORPUS="$CORPUS" SNAPSHOT_DIR="$SNAPSHOT_DIR" \
  BENCH_VALIDATE="$BENCH_VALIDATE" BENCH_RUNS=6 OUT="$CANDIDATE_JSON"
nix develop --accept-flake-config -c make bench-compare \
  BASE="$BASELINE_JSON" CAND="$CANDIDATE_JSON"
```

The repository does not currently carry a default replay corpus/snapshot pair, so
there is no zero-argument offline footprint regression command. If those inputs are
unavailable, record **NOT MEASURED** and the missing paths; never promote the
harness-only tests into an RSS/heap or throughput claim. `scripts/rss-sample.sh`
samples an already-running JVM and is therefore an operator/runtime measurement,
not an offline fallback.

The baseline is the reachable commit count of the clean, fully audited parent,
not the count of the bookkeeping commit itself. Record that count, create one
bookkeeping commit, and verify that the bookkeeping commit is the first commit
after the baseline:

```sh
audited_count=$(git rev-list --count HEAD)
printf '%s\n' "$audited_count" > .tech-debt-baseline
git commit -am "chore: record tech-debt baseline at $audited_count (sweep #$n)"
test "$(git rev-list --count HEAD)" -eq "$((audited_count + 1))"
bash scripts/tech-debt-check.sh 50
```

The expected post-commit output is `1/50`: the audit parent is the baseline,
and its bookkeeping commit is the first subsequent commit. Because the baseline
stores a reachable-history count rather than a SHA, a rebase can invalidate it.
After any final rebase, set it to `git rev-list --count HEAD^`, amend the
bookkeeping commit, and rerun the `1/50` check before fast-forward integration.
Then return the clean branch to the coordinator for verification, integration,
and worktree/branch cleanup.

Keep the sweep focused and time-boxed; large refactors get their own ADR.
