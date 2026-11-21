---
name: quality-audit
description: >
  Coordinator-driven massively parallel code-quality audit over the Bean
  node's Java main sources. Where a defect audit hunts bugs and a conformance
  audit hunts behavioural divergence, this hunts quality debt: DRY (one
  invariant encoded twice), YAGNI (speculative generality with zero callers —
  after the harness grep), functional-over-imperative where the package's own
  idiom says a stream states it clearer, immutable-over-mutable where
  possible, invalid states made unrepresentable (sealed types over
  sentinels), CLEAN shape (naming, single job, guard clauses), and comments
  that lie or commented-out code. Headless muse-spark scouts (the muse-scouts
  engine — GLM tokens reserved for the senior layers) sweep balanced
  batches against a closed seven-category taxonomy with a sketch-or-drop
  evidence bar, senior-reviewer validators (glm-max) refute taste noise
  (false DRY, hot paths, idiom fights, FFM contracts, harness-required and
  conformance-mandated surfaces), the coordinator machine-verifies every
  table-row anchor, and confirmed findings land in QUALITY.md. Use whenever
  the user asks for a code-quality audit, a clean-up, a DRY/YAGNI/refactor
  review, a cleanliness or tidiness pass over the node sources or a module,
  or says things like "audit the code quality", "chisel DRY/YAGNI", "make
  invalid states unrepresentable", "tidy this module".
---

# Quality Audit (cardano-bean)

Run the three-wave adversarial structure — scouts (cheap, wide) → validators
(expensive, deep) → coordinator double-verification — aimed at **code
quality**, not defects. The question is not "does it work?" (open defects
belong in DEFECTS.md) or "does it match upstream?" (that is a conformance
audit) but "is this the simplest code that says what it means?"

Bean has no AGENTS.md comment law or idiom law to appeal to (redeye's §2/§6
have no bean equivalent), so the bar rests on two gates, and every clause
below enforces one of them:

1. **Closed taxonomy** — a finding must be one of the seven categories
   below. Anything outside them is not a finding, however strongly felt.
2. **Sketch-or-drop** — every finding carries an AFTER sketch: the concrete
   replacement type/signature/pipeline, or a deletion. A finding you cannot
   sketch is an opinion; drop it.

Idiom is calibrated, not legislated: judgments measure against the package's
established bean idiom — sealed interfaces and records for message types,
deliberate zero-copy loops in the cbor codecs, concurrent state machines in
the consensus trackers, streams where the package already streams — never
against a textbook. The coordinator calibrates in Step 0; every scout's
HINTS must state the idiom of its batch.

Policy frame (AGENTS.md BUILD): the audit itself is read-only; landing
findings is a docs commit; fix waves are BUILD slices that run their affected
smoke/regression checks. Tests and conformance fixtures are data — fix waves
never edit them without explicit user authorization.

Invocation forms:

- `/quality-audit` — whole repo main sources.
- `/quality-audit <scope>` — one module/subtree.
- `/quality-audit <scope> category=<ID>[,<ID>]` — restrict to categories.

Roles (verify these agent definitions still map to the right models before
launching; probe one scout before any provider switch):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` — the ~1,200
  main-source files across bean-platform, benchmark, cbor, consensus, crypto,
  crypto-ffi-sodium, ledger-byron, ledger-conway, ledger-dijkstra,
  network-mux, network-protocols, node-app, node-diagnostics, node-diffusion,
  node-observability-api, plutus-uplc, storage, testkit. Exclude `lode/`
  (docs, runbooks, decisions — not code), vendored residue dirs
  (`tx-fuzzer/`, `sentry-*/`, `kalxas-*/`, `node-ops-*/`, `dex-pending/`),
  vendored non-Java (`*.hs`), generated code, and build output. Test sources
  are read-only here too: read them for blast radius, never file findings
  against them.
- **Audit tag**: short name used in `(discovered in <tag>)`. Default
  `quality-audit-YYYY-MM-DD`. The tag also allocates the QUALITY.md id
  prefix (Step 6).

## Categories — the closed taxonomy

| ID | Finding is | Never a finding |
|---|---|---|
| `DRY` | One invariant/algorithm/constant encoded at ≥2 sites that must move in lockstep; near-identical fragments (≥5 lines); copy-paste siblings. Quote every site; drifted copies ⇒ HIGH. | Incidental resemblance — fragments that look alike but guard different invariants. |
| `YAGNI` | Speculative generality: abstraction, parameter, variant, config knob, or feature flag with zero production callers (grep-verified — INCLUDING the harness grep below); one-implementation indirection whose sole caller could call the implementation directly; flexibility for a future TODO.md does not schedule. | Harness-required surface (benchmark/, testkit/, tools/, the node-app bench/forge/replay mains — see HARNESS-REQUIRED), protocol/runtime-required surface, or behaviour pinned by the conformance catalogue: check `conformance/` (vectors/, cbor-dataset/, ndc/, catalogue) and the `cddl/` pins first. |
| `FUNC` | An imperative shape a direct functional expression beats on clarity IN THIS PACKAGE'S idiom: loop + mutable accumulator where the package already uses streams and `Collectors.toUnmodifiableMap`/`groupingBy` would state the pipeline in one expression; a mutable flag steering control flow; an index loop that only iterates. | Paths PERF.md Part I/II or TODO.PERF.md flag (plutus-uplc CEK, cbor zero-copy codecs, storage write path), or a protocol clock (ForgeLoop slot deadline, diffusion hot path) — there the imperative shape is the point; chains longer or cleverer than the loop they replace; mutation that *is* the FFM contract. |
| `MUTABLE` | Immutability available but not taken: never-reassigned non-`final` field; collection built once then exposed (or kept) mutable; stored state that could be derived; needless interior mutability. | Actor/consensus state machines whose mutation is the design (LedgerStateTracker, GovernanceTracker, ForgeLoop, SnapshotUtxoLsm) — record only if the redesign is small, local, and sketched. |
| `INVALID-STATE` | A representable state the domain forbids: contradictory flag/enum pair; sentinel value (`-1`, empty, `null`) where `Optional`/enum/`NonEmpty…` type exists; tag+data pairs a sealed interface or enum variant makes unconstructible; validation done far from construction so an invalid instance can exist in between. | Untrusted input the code already mishandles — that is a defect for DEFECTS.md; record the type-level weakness here only, cross-referencing the defect. |
| `COMMENT` | A comment that CONTRADICTS the code it sits on — it asserts an invariant, unit, or behaviour the code no longer has (HIGH: a lying comment outranks a missing one, it is an active trap) — and commented-out code. Nothing else. | Missing or sparse comments (bean has no minimal-comment law: contract Javadoc on published surfaces, e.g. the CborReader slice-lifetime aliasing contract, is house style and earns its place); narrative a type/name "should" carry unless the comment actively misleads. |
| `SHAPE` | A name that says something the code does not do; a method with two jobs no single name covers; nesting that guard clauses would flatten; a boolean parameter whose call sites read as mysteries. | Formatting, import order, anything google-java-format owns. |

## Severity

Quality findings get **HIGH / MEDIUM / LOW** — never CRITICAL: a quality
finding that could corrupt anything on its own is in the wrong tracker
(DEFECTS.md).

- **HIGH** — copies of an invariant have *already drifted* between sites
  (e.g. a header-validation rule split between HeaderValidator and BlockForge);
  an invalid state is representable at a trust boundary (peer wire,
  disk/chain storage, mempool input crosses it); a comment contradicts the
  code it sits on; a YAGNI abstraction forces callers through a wrong model.
- **MEDIUM** — unambiguous single-category violation, bounded blast radius,
  mechanical fix.
- **LOW** — local polish: dead-variant deletion, `final`-ization, name fix.

## Step 0 — Recon

- Per-package file/line counts to plan batches:
  ```
  git ls-files '*/src/main/java/*.java' | xargs wc -l | awk '$2!="total" {n=split($2,a,"/"); pkg=a[1]"/"a[n-1]; s[pkg]+=$1; c[pkg]++} END {for (k in s) printf "%6d %3d %s\n", s[k], c[k], k}' | sort -rn
  ```
- Engine gate: `command -v muse` (scout wave runs headless); validator agent `senior-reviewer` still maps to GLM-5.3 @ max; probe one scout before any provider switch.
- **Calibrate the idiom**: skim 2–3 files per large module (a cbor codec, a
  consensus validator, a ledger-conway rule) and note each package's
  established shape — sealed types, records, streams vs deliberate loops,
  concurrent mutation. These notes feed the scout HINTS; validators refute
  against them (IDIOM), never against a textbook.
- Read the baselines: **QUALITY.md** (dedupe; may not exist on first run),
  **DEFECTS.md** and **GLM-DEFECTS.md** (an open defect on the same lines
  wins — never double-report), **PERF.md** and **TODO.PERF.md** (hot paths
  that legitimately stay imperative/mutable), **TODO.md** (areas scheduled
  for rewrite get no findings — they will be rewritten anyway; note and skip).

## Step 1 — Batching

Target ~800–2,700 lines per scout batch, keeping each batch inside one
package. Split oversized modules (node-app, ledger-conway,
network-protocols) by explicit file lists. Launch **all scouts in one
message** so they run concurrently.

## Step 2 — Scout wave (muse headless scouts)

Each scout gets this template (fill SCOUT-ID, SCOPE, HINTS):

```
READ-ONLY quality audit scout. Repo: cardano-bean. You must NOT create/modify/delete any file
and must NOT run builds or tests — static code reading plus grep/ripgrep lookups only.

Step 1: Read cardano-bean/QUALITY.md if it exists. Never re-report a row whose Location cell
is in your scope. Then build the defect digest for your scope:
  grep -n "<module>/src/main/java" cardano-bean/DEFECTS.md cardano-bean/GLM-DEFECTS.md | head -60
Any defect row whose Location cell cites a file in your scope WINS on those lines; do not
double-report it as quality.
Step 2: Read EVERY file in your scope fully. Hunt findings ONLY in these categories:
  DRY           — one invariant/algorithm encoded at >=2 sites that must move in lockstep
                  (quote every site; drifted copies are HIGH).
  YAGNI         — abstraction/parameter/variant/config with ZERO callers (grep-verify the
                  count yourself, INCLUDING benchmark/, testkit/, tools/, the Makefile
                  targets, and node-app bench/forge/replay mains); one-impl indirection.
  FUNC          — loop + mutable accumulator a stream pipeline states more clearly WHERE
                  THIS PACKAGE ALREADY STREAMS; mutable flag steering control flow.
  MUTABLE       — never-reassigned non-final field; needlessly mutable collection or
                  reference; stored state that could be derived.
  INVALID-STATE — contradictory flags/enums; sentinel values; validate-far-from-
                  construct; tag+data pairs a sealed type / enum variant makes
                  unconstructible.
  COMMENT       — a comment that CONTRADICTS the code it sits on (HIGH), or commented-out
                  code. NOTHING ELSE: missing comments and narrative a type/name should
                  carry are never findings.
  SHAPE         — misleading name; method with two jobs; deep nesting guard clauses
                  flatten; boolean parameter.
Step 3: For each candidate verify it survives the bar: (a) name its category; (b) sketch
the AFTER shape — the concrete replacement type/signature/pipeline or a deletion; (c)
state the blast radius — caller count, tests pinning this code; (d) re-read the cited
lines and confirm exact current line numbers. If you cannot sketch the better shape, it
is taste, not a finding — drop it.

SCOUT <id>. SCOPE (read all): <glob(s) or explicit files>.
HINTS: <2-4 batch-specific hints: likely cross-file duplication suspects, the idioms
already in use in THIS package (streams? records? sealed types? deliberate zero-copy
loops? concurrent state machines?), known hot paths to leave imperative.>

REPORT FORMAT — final message contains ONLY candidates (max 10, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: DRY|YAGNI|FUNC|MUTABLE|INVALID-STATE|COMMENT|SHAPE
SEVERITY: HIGH|MEDIUM|LOW
CLAIM: <one sentence>
EVIDENCE: <2-4 sentences with short exact code quotes from EVERY site involved>
AFTER: <the replacement: concrete type/signature/pipeline sketch, or "delete">
BLAST: <production caller count incl. harness grep; test files pinning this code>
If nothing clears the bar output exactly: NO CANDIDATES. Formatting preferences,
category-stretching, and missing-tests/missing-docs wishes are not findings.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- Merge cross-scout duplicates (adjacent batches share files), keeping the
  stronger evidence.
- **Complete cross-scope DRY**: duplication does not stop at batch borders.
  When a scout's EVIDENCE hints the fragment repeats outside its scope, grep
  for the sibling sites yourself and complete the finding — or drop the
  suspicion.
- Drop candidates restating an open QUALITY.md row, and any candidate whose
  `path:line` collides with an open DEFECTS.md or GLM-DEFECTS.md row
  (defect wins on the same lines). Scoped digest per batch:
  ```
  for f in <candidate files>; do grep -n "$f" DEFECTS.md GLM-DEFECTS.md; done
  ```
- Group survivors into validator batches of ≤10, batched by module so each
  validator builds one context.

## Step 4 — Validator wave (senior-reviewer agents)

Launch all validators in one message. Template:

```
You are the final-gate VALIDATOR for a code-quality audit of cardano-bean. READ-ONLY: no
file edits, no builds/tests; static reading plus grep only.

Below are N quality candidates reported by a scout. For EACH, independently: (1) open
every cited site and confirm line numbers and quotes; (2) re-verify mechanical claims
yourself — re-run the caller grep for YAGNI (including the harness grep), open every
fragment for DRY, read the full comment for COMMENT; (3) judge the AFTER sketch: would
it compile, behave identically, and be clearly clearer?; (4) try hard to REFUTE it with
these classes:
- FALSE-DRY: the fragments resemble each other but encode different invariants; merging
  them couples unrelated things. Duplication is cheaper than the wrong abstraction.
- HOT-PATH: PERF.md (Part I or Part II), TODO.PERF.md, or a protocol clock (ForgeLoop
  slot deadline, diffusion, cbor zero-copy decode, plutus-uplc CEK) makes the imperative
  or mutable shape the right one here.
- IDIOM: the sketch fights the package's established bean idiom or invents a second
  style beside it. Calibrate on neighbouring files in the same package (the HINTS state
  the idiom), never on a textbook.
- FFM-CONTRACT: mutation or comments around Arena/MemorySegment/jextract code (cbor
  zero-copy slices, crypto-ffi-sodium) are load-bearing — they ARE the aliasing/lifetime
  contract (e.g. the CborReader slice-lifetime contract).
- CONFORMANCE-SURFACE: the "dead" surface exists to match pinned behaviour — check
  conformance/ (vectors/, cbor-dataset/, ndc/, catalogue) and the cddl/ pins before
  calling it dead.
- HARNESS-REQUIRED: the "dead" surface exists to drive the verification harness.
  benchmark/ (JMH benches, soak), testkit/, tools/, and the node-app bench/forge/replay
  mains (ForgePoisonBench, ParallelSettledReplay, FromGenesisCertStateReplay, ...) have
  ZERO production callers BY DESIGN; so do classes reached only from Makefile targets
  (forge-bench, soak-regression, forge-slo, monitored-soak, sigma-oracle-soak,
  bench-nightly, bench-compare, turbo-sync-e2e). Grep benchmark/, testkit/, tools/ AND
  the Makefile before calling anything dead.
- CLARITY-LOSS: the rewrite is harder to read than the original. Clarity outranks
  purity, always.
- TEST-LOCK: the only fix path edits tests or conformance fixtures (data under this
  skill; never edited without explicit user authorization) — confirm this is genuinely
  so, then keep the verdict but mark it tests-pinned; do not refute for it.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED
FILE: <final path>:<line>
CATEGORY: <final category, corrected if mis-filed>
SEVERITY: <final HIGH|MEDIUM|LOW>
ROW: <SEVERITY> | <CATEGORY> | <one-sentence finding> (discovered in <tag>) | `<path>:<LINE>`
(the coordinator prepends Id and Status cells; omit ROW for REFUTED)
REASON: 2-4 sentences quoting the decisive code.

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration to restate if a validator drifts: reachability of the
invalid state and drift of the duplicated invariant set HIGH; latent
cleanliness (unwired code, internal-only surfaces) caps at MEDIUM, usually
LOW.

## Step 5 — Coordinator double-verification

1. **Personally read** the decisive region of every HIGH finding — 30
   seconds each with the Read tool; trust no agent's quotes, including the
   validator's.
2. **Machine-verify every table row.** Write accepted rows to a scratch file
   outside the repo (e.g. `/tmp/<tag>_block.md`) in the exact QUALITY.md
   table format, then check each Location cell resolves to code matching the
   claim, and that ids are unique within the block and against QUALITY.md:
   ```
   awk -F'|' '/^\|/ {id=$2; loc=$7; gsub(/[ `]/,"",id); gsub(/[ `]/,"",loc);
     if (id ~ /^[A-Za-z]+[0-9]+$/) {n=split(loc,a,":"); if (n==2 && a[2] ~ /^[0-9]+$/) print id, a[1], a[2]}}' /tmp/<tag>_block.md \
     | while read id f ln; do awk -v ln="$ln" 'NR==ln' "$f" | grep -q . || echo "MISSING $id $f:$ln"; done
   awk -F'|' '/^\|/ {id=$2; gsub(/[ `]/,"",id); if (id ~ /^[A-Za-z]+[0-9]+$/) print id}' /tmp/<tag>_block.md QUALITY.md 2>/dev/null | sort | uniq -d
   ```
   Zero MISSING and an empty uniq -d are the bar; eyeball that each printed
   line contains what the row describes.
3. Spot-check the mechanical claims: re-grep one caller count per YAGNI
   batch (including the harness grep — benchmark/, testkit/, tools/,
   Makefile), reopen one DRY fragment pair per module. A failed spot check
   means re-validating that whole batch, not patching the one entry.
4. Re-run dedupe within the block (same file may host several rows, never
   the same line+claim).

## Step 6 — Land in QUALITY.md

Maintain a root `QUALITY.md` (create on first run) in the BEAN TABLE
FORMAT, matching the DEFECTS.md house style:

`| Id | Status | Severity | Category | Finding | Location |`

- **Id**: the fixed tracker prefix `QT` + running number (QT1, QT2, …),
  continuing across passes — never a single letter (DEFECTS.md already
  burned `Q` and most others) and never a per-tag prefix: `(discovered in
  <tag>)` in the Finding cell identifies the pass, and the fixed prefix
  keeps ids unambiguous across every tracker in greps and conversation.
- **Status**: `not verified` → `confirmed` after validation plus coordinator
  read (rows normally land as confirmed); `disputed` / `refuted` for
  rejects; `done` once the fix and its checks land (rows stay in place —
  family trackers have no `.done` split).
- **Severity**: HIGH | MEDIUM | LOW. **Category**: one of the seven IDs.
- **Finding**: one sentence, ending `(discovered in <tag>)`.
- **Location**: `` `module/src/main/java/com/zw3rk/bean/…/File.java:LINE` ``
  in backticks, exactly like DEFECTS.md rows.

Row shape: `| QT1 | confirmed | HIGH | DRY | <finding> (discovered in <tag>) | `path:LINE` |`

Concurrent writers run on this repo: immediately before appending, re-read
TODO.md, DEFECTS.md, GLM-DEFECTS.md, PERF.md, and QUALITY.md (external
processes may have appended; never clobber). Append the block under existing
rows, separated by a blank line.

Commit `docs(quality): record <tag> <scope> quality audit findings` with a
body summarizing counts per category, refutation stats, and any tests-pinned
markers. Commit discipline: author and committer `Moritz Angermann
<moritz@zw3rk.com>`, commits signed, no `Co-authored-by`/`Signed-off-by`/
`Generated-with` trailers (scripts/check-commit-trailers.sh refuses them),
on a branch — the pre-commit hook refuses commits on master.

## Step 7 — Fix wave (offer, don't assume)

After findings land, offer to close the loop: group confirmed rows into work
orders (category × module) and dispatch `grunt-work` workers concurrently.
Each fix is a BUILD slice: a small `refactor(<module>): …` commit that
references the QUALITY id it resolves — house convention: a fix that
matters must trace to its tracker id (the related fail-closed mechanism
pins live-critical fix SHAs in `scripts/required-fix-commits.txt`, enforced
at deploy time by `scripts/check-required-fix-ancestry.sh`), compiles,
keeps the affected module's smoke/regression checks green (per
CONTRIBUTING.md, e.g. the module's `gradle :<module>:test`), and formats
only the edited files — never a repository-wide formatter. Tests and
conformance fixtures are data: tests-pinned rows are held back for explicit
user authorization, not worked around.

**Re-read before every patch** — stronger than usual, because concurrent
writer pipelines move master under you: re-read the target file, re-verify
the cited anchor still matches the finding, and re-base if it moved; use
separate worktrees for concurrent fixers and keep authors through fixes.

The coordinator diffs every fix commit against its row. **Behaviour is the
boundary**: a quality fix must be invisible to a conformance audit and must
never loosen a semantic check to land; if a fix would change observable
behaviour, the entry was a defect in disguise — retract it from QUALITY.md,
open it in DEFECTS.md (with its regression test, per CONTRIBUTING.md), and
handle it there.

## Lessons that keep this honest

- **Taste is the failure mode.** The closed taxonomy and the sketch-or-drop
  bar exist because quality is where scouts pad. A finding without an AFTER
  sketch is an opinion; an opinion never reaches the tracker.
- **False DRY costs more than duplication.** Two fragments that look alike
  while guarding different invariants must stay apart; merging them couples
  what evolution should be free to separate. Validators hunt this hardest.
- **"Unused" needs a harness grep first.** benchmark/, testkit/, tools/, the
  Makefile targets, and node-app's bench/forge/replay mains all read as dead
  to a grep that counts only production callers — by design. Verify why it
  exists before demanding its deletion.
- **Functional and immutable are means, not values.** The package's own
  idiom is the law (there is no AGENTS.md idiom clause to appeal to); a
  stream conversion on a PERF.md/TODO.PERF.md-flagged path (CEK, cbor
  codec, storage write path) or a cleverer-than-the-loop chain is a
  regression wearing a virtue costume. Clarity outranks purity, always.
- **A lying comment is the one HIGH comment finding.** Missing comments are
  never findings — bean has no minimal-comment law, and contract Javadoc on
  published artifacts is house style; a comment contradicting its code is
  an active trap, and commented-out code is the only other comment
  finding.
- **Tests and fixtures pin refactors.** BLAST must name the tests; a
  refactor that would need test or conformance-fixture edits is
  tests-pinned and waits for authorization, not a workaround.
- **Trackers are tables.** Every anchor lives in a Location cell; every
  machine check parses cells (path:line, id uniqueness), never prose.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.
  parallelism.

## Provenance

Ported from redeye's `quality-audit` skill (wave structure, closed
taxonomy, sketch-or-drop bar, validator refutation classes, fix-wave
discipline). Proven there: full run 2026-11-19 — 281 raw candidates →
238 confirmed, 34 refuted (12.5%). **Bean calibration pending**: no bean
run has happened yet; never cite bean numbers that do not exist. This port
re-anchors the comment law (bean has none: only lying and commented-out
comments are findings), calibrates idiom per package instead of by
constitution clause, adds the HARNESS-REQUIRED refutation class, and lands
table rows in QUALITY.md per the DEFECTS.md house format. Repo decision
records live in `lode/decisions/`; ADR-0040 and ADR-0041 are deliberately
unretained — do not lean on them.
