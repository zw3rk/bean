---
title: "Rule 7 tech-debt sweep - 2026-07-03"
date: 2026-07-03
type: Report
---

# 2026-07-03 Rule 7 tech-debt sweep

## Scope

- Branch: `tech-debt/72` (based off `master` `269ab0f10`)
- Pre-sweep `HEAD` commit count: `3317`
- Previous `.tech-debt-baseline`: `2610`
- Gate result before this sweep: `707/50` commits since the last recorded sweep (DUE).

Scoped to the governance ritual: analysis, safe low-risk cleanups, and the baseline
update `make verify-rules` requires. No large-class refactor and no runtime-behaviour
change. The accounting/checkpoint files (`LedgerAccountingProjection`,
`AccountingCheckpointStore`, `AccountingBootstrapCatchup`, `AccountingRelayCatchup`,
`BeanIndexMain`, `LedgerAccountingSeed`) were deliberately left untouched — a concurrent
sweep (#73) owns them.

## Findings

### Dead code / TODO triage — clean

- `TODO|FIXME|XXX|HACK` across all Rule 7 modules' `src/main` returned **3 hits, none
  actionable**:
  - `crypto-ffi-sodium/.../BlsVote.java` (2) — comments that *document* the upstream Leios
    prototype's own `FIXME: REMOVE THIS` demo hack; prose references, not our action items.
  - `bean-index/.../BeanIndexMain.java:592` — a `TODO(#164)` in a file owned by the
    concurrent #73 sweep; left untouched.
- Test / property / integration sources: **0** markers. Scripts / `*.gradle.kts`: only
  `XXXXXX` mktemp templates and `TODO_FILE` variables (false positives).
- **No `FIXME CLAUDE:` / `@claude:` review comments** anywhere.
- **No unused private methods** (every private method is referenced beyond its declaration).
- **No unused single-type imports** (spotless already enforces this).
- **No stale commented-out code** — every `//`-line that superficially matched (ending in
  `;`/`{`, or starting with `for`/`forge`/`return`/`while`) is legitimate prose or a
  documented native C-signature comment.
- **No `@Deprecated` main code.** `printStackTrace()`/`System.*.println` occurrences are
  intentional diagnostics in CLIs and logging classes (`ProtocolViolationLog`), not debug
  leftovers — left in place.

The main sources are exceptionally clean; the only meaningful debt is file size (below).

### File size — 19 files over ~1000 lines (deferred, noted for dedicated refactors)

Pre-existing; splitting them is out of scope for a safe sweep (each needs its own design):

| Lines | File |
|------:|------|
| 3145 | `bean-index/.../BeanIndexMain.java` |
| 2878 | `node-app/.../FullNodeMain.java` |
| 2610 | `node-app/.../MultiPeerFollower.java` |
| 2186 | `bean-index/.../RocksDbIndex.java` |
| 1896 | `ledger-conway/.../LedgerState.java` |
| 1438 | `node-app/.../NodeFollower.java` |
| 1414 | `ledger-conway/.../LedgerValidator.java` |
| 1405 | `plutus-uplc/.../UplcParser.java` |
| 1381 | `ledger-conway/.../SnapshotLoader.java` |
| 1346 | `ledger-conway/.../ConwayTx.java` |
| 1307 | `ledger-conway/.../HardForkApplyTxErrCodec.java` |
| 1275 | `bean-index/.../LedgerAccountingProjection.java` |
| 1254 | `ledger-conway/.../ScriptContextBuilder.java` |
| 1204 | `bean-index/.../http/OgmiosRpc.java` |
| 1164 | `node-app/.../sync/FromGenesisSync.java` |
| 1113 | `bean-wallet/.../ui/UtxoGraphView.java` |
| 1072 | `node-app/.../replay/Phase2GenesisSoak.java` |
| 1050 | `plutus-uplc/.../BuiltinCbor.java` |
| 1031 | `ledger-conway/.../Mempool.java` |

The largest keep growing (`BeanIndexMain` 3145, `FullNodeMain` 2878, `MultiPeerFollower`
2610); these are the top candidates when the next dedicated split/ADR is scheduled.

### Dependencies (rule 10) — clean

Non-test external runtime deps remain the sanctioned set: Bouncy Castle (`crypto`),
RocksDB JNI + Helidon webserver/http2 (`bean-index` indexer/HTTP), commons-compress +
zstd-jni (Mithril `.tar.zst` codec, ADR-0014), and JMH (`benchmark`). No new/unexplained
dependency.

### Docs / `lode/` reconciliation — fixed (this was silently red on master)

`make docs-check` was **failing on master** but the failure was masked: the sweep-common
`… | tail` idiom reports `tail`'s exit code, not the check's. On pristine master both
sub-checks exit non-zero:

- **`lode-check.sh`** — two broken links + a doc missing OKF frontmatter (all fixed here).
- **`lode-index.sh --check`** — 9 generated indices "stale". Root cause: the index sort
  ran without a pinned locale, so entry order depended on the ambient locale
  (uppercase-first under C vs case-insensitive under the nix dev shell's UTF-8 locale),
  reordering `REVIEW.md`/`SOURCES.md`. The committed indices are byte-ordered. Fixed by
  pinning `LC_ALL=C` on both sorts — deterministic across environments, no index churn.

Remaining `⚠ ADR numbering gap` warnings (0021→0034) are **non-fatal** and expected: the
deliberate dual-`0020` (`0020-leios-architecture.md` + `0020-history-truncation.md`) Leios
collision, whose resolution ("whichever integrates second renumbers") is a cross-branch
decision, not a sweep cleanup. Left as-is.

### ADRs / OPEN items — reviewed, no action

37 ADRs; the only "superseded/deprecated" mentions are legitimate cross-references (the
template + ADR-0004/0013 relating themselves to successors). 30 `OPEN:` items remain in
`lode/`; closing them requires per-item investigation beyond a safe sweep and was not
attempted here.

## Cleanups performed (safe, clearly-correct only)

1. `docs:` — ADR-0034 link `0020-segmented-immutabledb.md` → `0020-history-truncation.md`
   (ADR was renamed); `mini-protocol-coverage.md` link `../plan/…` → `../../plan/…` (one
   `../` short); added OKF frontmatter to `leios-index-design-synthesis.md`.
2. `scripts:` — pinned `LC_ALL=C` on the two `lode-index.sh` sorts (determinism).

Deferred (with rationale): the 19 oversized files (need dedicated splits/ADRs); the ADR
numbering gaps (cross-branch renumber decision); the 30 `OPEN:` items (per-item research);
the accounting files (owned by #73).

## Verification

- `bash scripts/tech-debt-check.sh` → DUE `707/50`, requested baseline `3317` (pre-sweep).
- Scan commands run: the Rule 7 `grep TODO|FIXME|XXX|HACK`, `find … -path "*/src/main/*"
  | xargs wc -l | awk '$1>1000'`, the runtime-dependency `grep`, plus bespoke unused
  private-method and unused-import scans (all clean).
- `nix develop -c shellcheck scripts/lode-index.sh` → clean (exit 0).
- `nix develop -c scripts/lode-check.sh` → exit 0 (`✓ lode docs: links resolve, ADRs
  numbered, OKF-conformant`); `nix develop -c scripts/lode-index.sh --check` → exit 0
  (`✓ lode index fresh`). `make docs-check` is now green (was red pre-sweep).
- `.tech-debt-baseline` recorded; `tech-debt-check` no longer DUE (see baseline commit).
- No runtime code changed, so no live RSS/heap sample was collected. No bug was found, so
  no regression test was added (rule 9 N/A this sweep).
