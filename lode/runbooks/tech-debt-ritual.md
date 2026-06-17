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

Branch for the sweep (`n` = the sweep number):

```sh
n=2
git checkout -b tech-debt/$n
```

**Dead code / TODOs** — triage every `TODO`/`FIXME` (including any `FIXME CLAUDE:`
review notes — fix and delete them):

```sh
grep -rnE "TODO|FIXME|XXX|HACK" --include="*.java" \
  cbor crypto network-mux network-protocols storage ledger-conway consensus config node-app
```

**File size** — split any source file over ~1000 lines (keep files small):

```sh
find . -name "*.java" -path "*/src/main/*" | grep -v build | xargs wc -l | awk '$1 > 1000'
```

**Tests** — coverage gaps (test-pairing) and a regression test for every bug fixed
since the last sweep (rule 9):

```sh
nix develop -c make lint
```

**Dependencies** — confirm runtime deps are still crypto-only (rule 10):

```sh
grep -rhnE "^[[:space:]]*(implementation|api|runtimeOnly)\(" --include="*.gradle.kts" . \
  | grep -avE "test|jqwik|junit|project\("
```

**Docs** — reconcile `lode/` with reality; close resolved `OPEN:` items; review ADRs
for anything now superseded:

```sh
nix develop -c make docs-check
```

**Performance** — re-check the footprint harness (RSS/heap) hasn't regressed.

Record the new baseline and merge the branch into `master`:

```sh
git rev-list --count HEAD > .tech-debt-baseline
git commit -am "chore: record tech-debt baseline at $(git rev-list --count HEAD) (sweep #$n)"
git checkout master && git merge --ff-only tech-debt/$n && git branch -d tech-debt/$n
```

Keep the sweep focused and time-boxed; large refactors get their own ADR.
