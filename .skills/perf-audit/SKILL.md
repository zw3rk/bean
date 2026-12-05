---
name: perf-audit
description: >
  Coordinator-driven massively parallel performance audit over the Bean
  node's Java main sources — the perf sibling of a defect audit
  (DEFECTS.md), a conformance audit, and a code-quality audit. Hunts
  honest-workload cost amplification: algorithmic complexity on hot paths
  (O(n²) block/tx processing), hot-path allocation and copying, redundant
  recomputation, lock contention, blocking calls on event-loop/consensus
  threads, sleep-poll and spin loops, and unbounded memory growth. Headless muse-spark scouts (the
  muse-scouts engine — GLM tokens reserved for the senior layers) sweep balanced batches against a closed category
  taxonomy with a hotness-or-drop evidence bar (named frequency anchor,
  amplification shape, fix sketch — never invented numbers),
  senior-reviewer validators (glm-max) refute via not-hot/small-n/
  jit-ffm-friendly/protocol-bound classes, contested claims are settled by
  JMH or scratch measurement because execution beats argument, and
  confirmed findings land as PF rows in DEFECTS.md plus PERF.md Part II
  entries. Use whenever the user asks for a performance or perf audit, a
  hot-path hunt, a throughput, latency, or memory review, "profile the
  code", "why is it slow", "make the node faster", or a PERF.md sweep.
---

# Perf Audit (cardano-bean)

Run the three-wave adversarial structure — scouts (cheap, wide) →
validators (expensive, deep) → coordinator double-verification — aimed at
**performance**, not correctness. The family questions: does it work?
(defects → DEFECTS.md) — does it match upstream? (conformance audit) — is
it the simplest code that says what it means? (quality audit) — and here:
**what does it cost, and is that cost honest on an honest workload?**

The bar is the repo's own instruments, and bean's constitution is
instrument-first in its own shape: PERF.md **Part I** records *measured*
numbers only (the `plutus-uplc` waves, Bean vs Amaru vs cardano-node on
the 3,997-script NDC `uplc-turbo` and 89-script `plutus-vm-benchmark`
suites); PERF.md **Part II** records static complexity/allocation/lock
*shapes* and explicitly says "This is a source review, not a profile.
Nothing here is a measured speedup"; committed baselines live in
`config/perf/baseline-<runner>-<flavour>.json` behind `make
bench-compare`'s 25% regression gate. Bean has no event-loop clause to
cite (no redeye §6/§1 equivalents): a POLLING finding stands on the
selector/condition/queue alternative that exists, not on a constitution
section. Tests and conformance fixtures are data — read for reachability,
never file findings against them. The AGENTS.md BUILD policy frames the
whole run: the audit itself is read-only, landing is a docs commit, fix
waves are BUILD slices with their affected smoke/regression checks.

The hazard specific to this audit: **unmeasured claims**. Static reading
produces suspects, not verdicts. Three gates do the work:

1. **Closed taxonomy** — a finding must be one of the seven categories
   below.
2. **Hotness-or-drop** — every finding names its **frequency anchor**
   (block import, chain-sync/block-fetch message loop, mempool submit,
   forge per-tx, Praos slot tick, diffusion fan-out, snapshot/turbo-sync
   path, soak replay — traced by a caller chain, not asserted) and an
   **amplification shape** ("per block × certified-history size", "one
   clone per delegator"), plus an AFTER sketch. Startup and one-shot code
   is almost never a finding.
3. **No fabricated numbers** — complexity and allocation *shapes* are
   recordable; nanoseconds, throughput, and memory figures are not, until
   measured (Step 6) or already present in Part I / a committed baseline.
   Never launder an estimate into a baseline.

Invocation forms:

- `/perf-audit` — whole repo main sources.
- `/perf-audit <scope>` — one module/subtree.
- `/perf-audit <scope> category=<ID>[,<ID>]` — restrict to categories.

Roles (verify these agent definitions still map to the right models before
launching; probe one scout before any provider switch):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` — the ~1,200
  main-source files across bean-platform, cbor, consensus, crypto,
  crypto-ffi-sodium, ledger-byron, ledger-conway, ledger-dijkstra,
  network-mux, network-protocols, node-app, node-diagnostics,
  node-diffusion, node-observability-api, plutus-uplc, storage, testkit.
  Exclude `lode/` (docs, runbooks, decisions), vendored residue dirs
  (`tx-fuzzer/`, `sentry-*/`, `kalxas-*/`, `node-ops-*/`, `dex-pending/`),
  vendored non-Java (`*.hs`), and generated code. `benchmark/` (the JMH
  benches and mains) and the node-app bench/forge/replay mains are the
  *measurement instruments* — read them as tooling, never file findings
  against them. Test sources and conformance fixtures are data: read for
  reachability, never file against.
- **Audit tag**: default `perf-audit-YYYY-MM-DD`.

## Categories — the closed taxonomy

| ID | Finding is | Never a finding |
|---|---|---|
| `COMPLEXITY` | O(n²)/O(n·m) where a single hash-indexed or sorted pass exists, on a path that scales with block/tx/peer count. Quote the nested iteration and the bound on n. | Complexity over a protocol-bounded tiny n (a committee of 3, a header's KES evolutions); asymptotics without a scaling n. |
| `ALLOCATION` | Hot-path allocation or copying: per-iteration boxing/collection churn, defensive copies per call (PF precedents: PF1 clones each freshly built immutable file, PF2 clones a pool-id key per delegator, PF128 allocates a BigInteger per Byron input), intermediate buffers where a counting/zero-copy pass suffices, String concat or `Hex.formatHex` in loops, `byte[]` churn in the cbor codec paths, per-item fsync. | Cold-path garbage the JIT/TLAB absorbs for free; one-shot setup. |
| `REDUNDANT-WORK` | Loop-invariant work inside the loop; repeated map lookups one entry-set pass replaces; re-serialization/re-hashing of unchanged data; the same signature/proof verified twice in one pipeline; whole re-decodes on accessor calls (see PF6: W42 sub-transaction set fully decoded on every accessor call). | Memoization that would add contention or staleness for a negligible hit. |
| `CONTENTION` | Locks held across I/O, serialization, or native/FFM calls; coarse `synchronized` on hot accessors; lock-scope wider than the invariant it guards (Part II precedents: `EbTxStore` pruneBelow/pruneUncertifiedBelow stalling live deposits, `LsmUtxoStore` compactOnce holding the store monitor through merge+fsync). | Contention on cold/admin paths. |
| `BLOCKING` | Synchronous I/O, `get()`/`join()`, or disk flushes on event-loop, consensus, mux, or actor threads; head-of-line blocking in chain-sync/block-fetch/tx-submission dispatch loops. | Blocking on dedicated IO threads where the design parked it deliberately. |
| `POLLING` | Sleep-poll or spin loops where a selector, condition, queue, or scheduled deadline exists. | Park-until-protocol-clock waits (the Praos slot tick, the Leios pipeline rate) — the protocol *is* the clock; deliberate brief spin-then-park handoffs (the `DeepStack` BatonWorker pattern from Part I). |
| `GROWTH` | Unbounded queues/caches/maps from honest traffic: no eviction, no bound, no prune; journals replayed wholly into memory; per-peer state never reclaimed. | Malicious-input-triggered exhaustion — that is a defect (DEFECTS.md owns it; defect wins on the same lines). |

## Severity

- **CRITICAL** — honest traffic alone can stall or kill the node:
  unbounded growth toward OOM on the block path, a liveness halt
  (head-of-line starvation of block import), an fsync storm that cannot
  keep pace with slot timing.
- **HIGH** — per-block/per-tx/per-peer-message amplification: the
  complexity, allocation, or durability cost multiplies with network load
  (matches the PF precedent: PF1–PF5-tier per-item clones and rehashes;
  Part II's HIGHs are lock stalls on live settlement paths).
- **MEDIUM** — warm-path waste; cost doubled or fixed overhead per
  operation where it is per-batch in principle.
- **LOW** — cold-path or local waste; recorded for the map, fixed in
  passing.

Boundary with DEFECTS.md: if a malicious peer or crafted input is required
to trigger the cost, it is a resource-exhaustion **defect** — the defect
wins on the same lines. PERF.md records what honest traffic pays.

## Step 0 — Recon

- Per-module file/line counts to plan batches:
  ```
  git ls-files '*/src/main/java/*.java' | xargs wc -l | awk '$2!="total" {split($2,a,"/"); s[a[1]]+=$1; c[a[1]]++} END {for (k in s) printf "%6d %3d %s\n", s[k], c[k], k}' | sort -rn
  ```
  (Current shape: node-app ~185k lines, ledger-conway ~101k,
  network-protocols ~49k, plutus-uplc ~29k, consensus ~28k, then storage,
  ledger-dijkstra, node-diagnostics, and the tail.)
- Engine gate: `command -v muse` (scout wave runs headless); validator agent `senior-reviewer` still maps to GLM-5.3 @ max; probe one cheap scout before any provider switch.
- Read **PERF.md fully** — Part I is the measured baseline (its numbers
  are the only perf numbers you may cite, and only as measured facts);
  Part II is the dedupe baseline *and* the style precedent for landing.
  Never re-report an existing Part II location.
- Read DEFECTS.md **and GLM-DEFECTS.md** (an open defect on the same
  lines wins — never double-report), and build the PF digest: PF1–PF129
  are static perf findings living as DEFECTS.md table rows; grep both
  DEFECTS.md and DEFECTS.done.md (`grep -n "^| PF" DEFECTS.md
  DEFECTS.done.md`). A PF row already in DEFECTS.done.md (resolved) whose
  fix current code proves wrong, incomplete, or unwired is re-opened as
  `fix-incomplete(PF<n>)` and lands as a fresh PF row.
- Read TODO.PERF.md (optimizations already scheduled there get no
  finding — the backlog owns them) and TODO.md (areas scheduled for
  rewrite get no findings — they will be rewritten anyway).

## Step 1 — Batching

Target ~800–2,700 lines per scout batch, one module (or package within
node-app/ledger-conway/network-protocols) per batch; hot-path modules
(storage, cbor, consensus import, crypto verify at the FFM boundary,
ledger apply, network-protocols message loops) deserve finer batches than
cold ones (config, CLI, diagnostics formatting). Launch **all scouts in
one message**.

## Step 2 — Scout wave (muse headless scouts)

Each scout gets this template (fill SCOUT-ID, SCOPE, HINTS):

```
READ-ONLY perf audit scout. Repo: cardano-bean. You must NOT create/modify/delete any file
and must NOT run builds, tests, or benchmarks — static code reading plus grep only.

Step 1: Build the dedupe digest for your scope:
  grep -n "^| PF" cardano-bean/DEFECTS.md cardano-bean/DEFECTS.done.md | grep "<module>/src/main/java"
  grep -n "<module>/src/main/java" cardano-bean/PERF.md cardano-bean/TODO.PERF.md | head -60
Never re-report a PF row or PERF.md Part II entry whose Location is in your scope (open or
resolved). Exception: current code proves a resolved PF's fix is wrong, incomplete, or
unwired — report it as fix-incomplete(PF<n>). Any open DEFECTS.md/GLM-DEFECTS.md defect row
on the same lines wins; do not double-report it as perf.
Step 2: Read EVERY file in your scope fully. Hunt findings ONLY in these categories:
  COMPLEXITY      — nested iteration over block/tx/peer-scaled n where one hash-indexed
                    or sorted pass exists.
  ALLOCATION      — hot-path alloc/copy churn; per-item buffers, boxing, defensive clones,
                    String/Hex concat; per-item fsync.
  REDUNDANT-WORK  — invariant work inside loops; repeated lookups; re-verification of
                    already-verified signatures/proofs; whole re-decode on accessor calls;
                    re-encoding unchanged data.
  CONTENTION      — locks across I/O/serialization/native calls; coarse synchronized;
                    lock-scope wider than the guarded invariant.
  BLOCKING        — sync I/O, get()/join(), disk flush on event-loop/consensus/mux/actor
                    threads; head-of-line blocking in dispatch loops.
  POLLING         — sleep-poll/spin where a selector/condition/queue/deadline exists.
  GROWTH          — unbounded queues/caches/maps from HONEST traffic; no evict/bound/
                    prune; per-peer state never reclaimed. (Malicious-input exhaustion
                    is a defect — not yours.)
Step 3: For each candidate verify the bar: (a) name its category; (b) FREQUENCY — trace
the caller chain from the code to a frequency anchor (block import, chain-sync/block-fetch
message loop, mempool submit, forge per-tx, Praos slot tick, diffusion fan-out,
snapshot/turbo-sync path, soak replay) and name it; startup/one-shot code is out;
(c) AMPLIFICATION — the cost shape ("one clone per delegator", "O(history) scan per
deposit"), never invented milliseconds or bytes; (d) AFTER — the fix sketch (hoist, index,
batch, cache, move off-thread, event-driven wait); (e) re-read cited lines, confirm
current line numbers.

SCOUT <id>. SCOPE (read all): <glob(s) or explicit files>.
HINTS: <2-4 batch-specific hints: the known frequency anchors reaching this package,
protocol-bounded small n's to respect, lock/actor structure to check scope against,
deliberate zero-copy or spin-then-park shapes that are Part I design, not waste.>

REPORT FORMAT — final message contains ONLY candidates (max 10, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: COMPLEXITY|ALLOCATION|REDUNDANT-WORK|CONTENTION|BLOCKING|POLLING|GROWTH
SEVERITY: CRITICAL|HIGH|MEDIUM|LOW
CLAIM: <one sentence>
FREQUENCY: <anchor + caller chain>
AMPLIFICATION: <cost shape, no invented numbers>
EVIDENCE: <2-4 sentences with short exact code quotes>
AFTER: <fix sketch>
If nothing clears the bar output exactly: NO CANDIDATES. Cold-path tidy-ups, asymptotics
without a scaling n, and style preferences are not findings.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- Merge cross-scout duplicates, keeping the stronger evidence.
- **Complete cross-scope chains**: contention and blocking findings span
  caller/callee batches — when a scout's evidence stops at a batch border,
  follow the chain yourself (Read/grep) and complete the frequency trace.
- Drop candidates restating a PERF.md Part II entry, a PF row, or a
  TODO.PERF.md backlog item, and any whose `path:line` collides with an
  open DEFECTS.md or GLM-DEFECTS.md row (defect wins). Scoped digest per
  batch:
  ```
  for f in <candidate files>; do grep -n "$f" DEFECTS.md GLM-DEFECTS.md; done
  ```
- Group survivors into validator batches of ≤10 by module.

## Step 4 — Validator wave (senior-reviewer agents)

Launch all validators in one message. Template:

```
You are the final-gate VALIDATOR for a performance audit of cardano-bean. READ-ONLY: no
file edits, no builds/tests/benchmarks; static reading plus grep only.

Below are N perf candidates reported by a scout. For EACH, independently: (1) open the
cited sites, confirm lines/quotes; (2) re-trace the caller chain to the claimed
frequency anchor yourself — do not trust the scout's chain; (3) check the amplification
shape against real bounds on n; (4) try hard to REFUTE it with these classes:
- NOT-HOT: the path is startup, admin, or rare; frequency anchor unreachable.
- SMALL-N: n is protocol-bounded tiny; the complexity claim is true and irrelevant.
- MEASURED-IRRELEVANT: PERF.md (Part I or Part II) or TODO.PERF.md shows the path is
  dominated by other cost, or the shape was already measured/optimized there.
- JIT-FFM-FRIENDLY: the "waste" is deliberate for JIT inlining (Part I Wave 10's C2
  bytecode-budget work), TLAB allocation, cache seeding (BuiltinCbor's write-through
  caches), or FFM segment safety at the crypto-ffi-sodium boundary; the fix would
  deoptimize or add native transitions.
- FALSE-SAVINGS: the fix adds allocation, contention, or staleness elsewhere (pooling
  that loses to the JIT, caching that contends).
- PROTOCOL-BOUND: the cost is mandated by the protocol clock (Praos slot timing, Leios
  pipeline rate) — no code change makes the protocol faster.
- DEFECT-REFILE: the trigger requires a malicious peer/crafted input — output a
  DEFECTS.md-style defect claim (VERDICT: DEFECT-REFILE) for the coordinator to file
  through the defect process; do not confirm as perf.
- TEST-LOCK: only fix path edits tests or conformance fixtures (data under this skill) —
  keep verdict, mark tests-pinned.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED | DEFECT-REFILE
FILE: <final path>:<line>
CATEGORY: <final>
SEVERITY: <final CRITICAL|HIGH|MEDIUM|LOW>
ROW: | confirmed | <sev lowercase> | <one-sentence finding> (discovered in <tag>) | `<path>:<LINE[-LINE]>` |
(the coordinator prepends the PF Id cell; omit ROW for REFUTED)
ENTRY: Cost: <lock stall|asymptotic|allocation|recompute|...> / Grows with: <what> /
Caller: <entry file or wiring> / Hot path: <the traced frequency anchor> (feeds the
PERF.md Part II entry; omit for REFUTED)
REASON: 2-4 sentences quoting decisive code.

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration to restate if a validator drifts: match the repo's
own precedent for the same module (the PF block's HIGHs are per-item
clones and rehashes on live paths, Part II's HIGHs are lock stalls on
settlement paths, its LOWs are local scans like an O(P) readiness walk
per forged block); anything an honest workload cannot make the node feel
caps at MEDIUM.

## Step 5 — Coordinator double-verification

1. **Personally read** the decisive region of every CRITICAL and HIGH.
2. **Machine-verify every table row** (scratch file outside the repo,
   e.g. `/tmp/<tag>_block.md`, rows in the exact DEFECTS.md five-column
   format; Location cells may be `path:line` or `path:line-line`):
   ```
   awk -F'|' '/^\| PF[0-9]+ \|/ {id=$2; loc=$6; gsub(/[ `]/,"",id); gsub(/[ `]/,"",loc);
     split(loc,a,":"); if (a[1] ~ /java$/ && a[2] ~ /^[0-9]+/) print id, a[1], a[2]}' /tmp/<tag>_block.md \
     | while read id f rng; do ln=${rng%%-*}; awk -v ln="$ln" 'NR==ln' "$f" | grep -q . || echo "MISSING $id $f:$ln"; done
   awk -F'|' '/^\| PF[0-9]+ \|/ {id=$2; gsub(/[ `]/,"",id); print id}' /tmp/<tag>_block.md DEFECTS.md DEFECTS.done.md | sort | uniq -d
   ```
   Zero MISSING and an empty `uniq -d` are the bar; eyeball that each
   printed line contains what its row describes.
3. Spot-check hotness: re-trace one caller chain per module to its
   frequency anchor. A failed spot check re-opens that whole batch.
4. Re-run dedupe within the block (same file may host several rows,
   never the same line+claim).

## Step 6 — Measurement where feasible (execution beats argument)

For every contested CRITICAL/HIGH — and for any finding whose validator
verdict hinged on NOT-HOT, SMALL-N, or FALSE-SAVINGS — settle it by
execution, not argument, using the repo's instruments:

- **JMH (`benchmark/` module)**: run an existing bench or a new scratch
  bench written *outside the repo*, over the already-built jars — plain
  `java` or `jshell --class-path <built jars>`. Do not enter the Nix dev
  shell for this (it currently hangs); prebuilt jars are the path.
- **`make forge-bench`** — 10k-tx mempool, fresh and pre-build hit; fails
  on work-count bounds, the ms budget is advisory unless
  `BEAN_FORGE_BENCH_STRICT_MS=1`; report lands in
  `build/forge-bench/report.txt`.
- **`make bench-nightly`** then **`make bench-compare`** — the
  runner-stable JMH subset (Ed25519 verify, block decode, cert-state
  fold, block packer, UTxO lookup, witness verify) against the committed
  `config/perf/baseline-<runner>-<flavour>.json`; fails only on a >25%
  regression beyond the error bars. `BENCH_JAVA=<java>` profiles another
  JDK (e.g. GraalVM). Full `gradle :benchmark:jmh` covers the
  mempool/parallel benches but needs ~6 GB and cores.
- **`make soak-regression`** — the ~40-minute real-data monitored-soak
  replay; use deliberately, when only replay-scale evidence settles the
  argument.

Time the *before* and AFTER sketch at two representative sizes (typical
and adversarial-honest: a full block, a saturated mempool). One
measurement outranks any amount of adjudication, and its
method/workload/environment are recorded with the finding per PERF.md's
instrument-first rule. Findings that cannot be measured (contention
shapes, protocol interleavings) stay source-argued and are marked
`(unmeasured)` — exactly like Part II's own "Stall duration was not
measured." **Never wire any of these into `make check`**; the Makefile
marks every perf target `never in check` and the audit does not change
that.

## Step 7 — Land in DEFECTS.md + PERF.md Part II

Confirmed findings land in **both** trackers — the PF row is the durable
id, the Part II entry is the analysis:

1. **PF rows in DEFECTS.md** (the static perf findings live as table rows
   in the Index table's PF block, currently ending at PF129). Continue
   the PF series numerically from the next free number — re-verify
   immediately before appending by grepping the tail of DEFECTS.md *and*
   DEFECTS.done.md for the highest PF id (concurrent writers may have
   extended the series; resolved rows move to DEFECTS.done.md, so both
   files bound the allocation). Row shape, matching the PF block's house
   format (lowercase severity, Location in backticks, `line` or
   `line-line`):
   `| PF130 | confirmed | high | <one-sentence finding> (discovered in <tag>) | \`module/src/main/java/com/zw3rk/bean/…/File.java:LINE\` |`
   Update the PF range in the Counts note (PF1–PF129 → PF1–PFn).
2. **PERF.md Part II entry** under its `### NN <area>` section — the
   existing areas are 01 Storage, 03 Consensus, 04 Leios, 05 Ledger data
   plane, 06 Ledger governance and other eras, 07 Mux/chain-sync/
   block-fetch, 08 Tx-submission and peer selection, 09 Node pipeline,
   10 Forge/sync/replay/diffusion; a genuinely new area gets the next
   number (`### 11 …`). Match the established entry field set exactly
   (its format is law): `#### <tag>-<area>-<n> <imperative title>`, then
   Severity / Cost / Grows with / Location / Caller / Hot path /
   Mechanism (the validator's REASON + ENTRY feed this), a second-read
   note, and a short exact code quote. No invented numbers — unmeasured
   costs say so.

Concurrent writers run on this repo: immediately before patching, re-read
TODO.md, TODO.PERF.md, DEFECTS.md, DEFECTS.done.md, GLM-DEFECTS.md, and
PERF.md (external processes may have appended; never clobber). Append
under existing entries, separated by a blank line.

Commit `docs(perf): record <tag> <scope> perf audit findings` with counts
per category, refutation stats, measurement results, and any
fix-incomplete reopenings. DEFECTS.md is a git-excluded machine-local file
(PF rows never ride a commit) — the tracked PERF.md Part II entries are
what this commit carries; `--allow-empty` only if PERF.md itself did not
change. Commit discipline: author and committer
`Moritz Angermann <moritz@zw3rk.com>`, signed, no attribution trailers
(`scripts/check-commit-trailers.sh` refuses them), on a branch — the
pre-commit hook refuses commits on master.

## Step 8 — Fix wave (offer, don't assume)

Offer to close the loop: work orders grouped by category × module,
dispatched concurrently in separate worktrees. A perf fix lands **only
with a before/after measurement** (a Step 6 probe, `bench-compare`
against the committed baseline, or a targeted bench run) — a perf fix
without a measurement is a regression waiting for a witness — as
`perf(<module>): …` commits referencing the PF id they resolve (house
convention; live-critical fixes also pin SHAs via
`scripts/required-fix-commits.txt`, enforced at deploy time by
`scripts/check-required-fix-ancestry.sh`), tests green and untouched;
tests-pinned entries wait for explicit user authorization. New files
carry the zw3rk two-line Apache-2.0 header
(`config/license-header.txt`; `scripts/check-license-headers.sh`
enforces it), fixes format only edited files, and BUILD policy runs the
affected smoke/regression checks — never `make check` wiring for perf
targets. Check `lode/decisions/` before proposing an AFTER that
contradicts a recorded decision. The coordinator diffs every fix commit
against its PF row and its promised AFTER shape; a fix that would loosen
a protocol, consensus, ledger, or rollback semantic check to gain speed
does not land — re-file it as what it is.

## Lessons that keep this honest

- **Static reading produces suspects, not verdicts.** Hotness-or-drop
  filters; measurement settles. The argument that survives no probe is
  the one that was never checked.
- **Small-n complexity claims are the #1 scout fantasy.** A committee of
  3 makes O(n²) free. Validators check the bound on n before the loop
  shape.
- **Honest vs malicious is the tracker boundary.** Honest traffic pays
  PERF.md; crafted input is DEFECTS.md. Filing exhaustion under perf
  hides its soundness nature.
- **Allocation intuition loses to the JIT regularly.** TLAB allocation
  is nearly free; Part I's whole Wave 10 was spent buying C2 inlining.
  Object pools and defensive caching "fixes" often regress. Demand the
  FALSE-SAVINGS check before believing any pooling sketch.
- **Blocking the event loop outranks burning CPU.** A spinning core
  wastes a core; a blocked dispatch or settlement thread stalls the
  node. Severity follows liveness first.
- **Frequency anchors scale with the network** — per-block,
  per-peer-message, per-tx grow with adoption; startup and config never
  do. Costs that grow with retained history grow with time even at
  constant traffic.
- **Instrument-first is constitutional here.** Part I's measured numbers
  and `config/perf/` baselines are the only perf numbers; everything
  else stays a shape until Step 6 measures it. Never fabricate bean
  stats or baseline figures.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.

## Provenance

Ported from redeye's `perf-audit` skill (wave structure, closed
seven-category taxonomy, hotness-or-drop bar, no-fabricated-numbers
rule, validator refutation classes, measurement-settles-arguments
discipline; redeye's own provenance: wave structure from its
`adversarial-audit`, first run 2026-11-19 at commit `0eb22f5` — 39
scouts over 67.6k lines → 141 merged candidates → 103 PERF.md entries
(16 HIGH / 39 MEDIUM / 48 LOW), 20 REFUTED, 18 DEFECT-REFILED, 9
fix-incomplete reopenings). **Bean calibration pending**: no bean run
has happened yet; never cite bean numbers that do not exist — the
existing bean corpus is DEFECTS.md's PF1–PF129 and PERF.md Part II's 94
confirmed source-review findings. This port re-anchors the constitution
bean-native (Part I measured waves + `config/perf/` baselines instead of
a header clause; BUILD policy instead of §6), rewrites the landing for
table rows (dual landing: PF rows in DEFECTS.md + Part II area entries),
and swaps the measurement tooling to the JMH `benchmark/` module and the
Makefile's perf targets (`forge-bench`, `bench-nightly`/`bench-compare`,
`soak-regression`) — none of which ever enter `make check`. Repo
decision records live in `lode/decisions/`.
