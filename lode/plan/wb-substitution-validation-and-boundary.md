---
type: Plan
title: "Workbench substitution — validation thresholds and repo boundary"
---

# Workbench substitution — validation thresholds and repo boundary

**Status:** proposal, 2026-10-30. No production code changed by this document.
No workbench internals are described here from source — no workbench source
exists in this repository, so every statement about the upstream workbench
below is a **provisional assumption** flagged as such, grounded instead on
`lode/research/performance/iog-perf-frameworks.md` (Tier 1 inventory) and
`lode/research/reference-nodes/cardano-node-trace-parity.md` (trace envelope).

**What "workbench substitution" means here.** Replace the cardano-node
workbench (profile → materialize cluster → tx-generator load → cardano-tracer
collects LogObjects → locli reduces to CDF report) with a bean-side equivalent
that measures the same quantities — per-block adoption timelines and load
throughput — for bean nodes. The metric definitions to reuse, not reinvent,
are locli `BlockProp` (`bench/locli/src/Cardano/Analysis/BlockProp.hs`):
forger `Forged → Adopted → Announced`, observer
`Noticed → Requested → Fetched → Sending → Adopted → Announced`, aggregated
into CDFs (`Data/CDF.hs`).

---

## 1. Numeric pass/fail thresholds

All thresholds are **provisional**: Phase 0 must re-pin them from a measured
no-slowdown baseline on the reference machine, and comparisons are valid only
within the same machine record (baselines README rule). A run that fails the
correctness coupling (§1.5) is void, never a pass. Assumed mainnet slot
length 20 s; block interval on the target network sets the lag scale.

### 1.1 Adoption-time CDF (per locli `cdfPeerAdoption` / `cdfForgerAdoption`)

Computed per observer over the `Noticed → Adopted` (observer) and
`Forged → Adopted` (forger) timelines, joined on block hash, exactly as
`BlockProp` joins on (`ns`, block hash). Thresholds apply **per epoch window
independently** — never averaged across epochs (§1.3).

| Metric | Pass | Fail |
|---|---|---|
| Observer adoption p50 (`Noticed → Adopted`) | ≤ 1.5 s | > 1.5 s |
| Observer adoption p95 | ≤ 5.0 s | > 5.0 s |
| Forger self-adoption p95 (`Forged → Adopted`) | ≤ 2.0 s | > 2.0 s |
| Blocks adopted later than 1 slot after forge | 0 | ≥ 1 (per epoch window) |

Rationale for the scale: the forge SLO already gates slot-to-sent p90 at
150 ms (`scripts/forge-slo.py --p90-max`, default); adoption adds one
fetch + validate + apply round-trip, so a p50 an order of magnitude above
the forge bound with a p95 inside half a slot is the healthy shape. If the
Phase-0 baseline shows the network under test cannot meet these, the owner
re-pins them from the baseline — the CDF *method* (percentiles over
hash-joined timelines) is the requirement, the numbers are the proposal.

### 1.2 Sustained tx/s at no-slowdown, with noise band

"No-slowdown" is defined, not eyeballed: at offered load L, over a 30-minute
steady window,

- adopt throughput (blocks/s reaching `Adopted` on every observer) ≥ block
  production rate, i.e. tip lag stays bounded (cf. the 228 s mid-flood lag in
  `lode/plan/leios-adopt-throughput-under-load.md` — that shape is a fail);
- mempool depth bounded (no monotone growth; Track C lesson: the chain drains
  ~5.5 tx/s on magic-164, so offered ≫ drained must be *rejected*, not held);
- zero forge vetoes attributable to staleness (`enfSkip=0` analogue).

| Metric | Pass | Fail |
|---|---|---|
| Sustained offered load without slowdown onset | ≥ profile rate for 30 min (initial proposal: 200 tx/s, cf. Track C ladder 239.55 tx/s brief) | slowdown onset below profile rate |
| Throughput regression vs baseline (`bench-compare` rule) | within max(5%, 2×MAD) of baseline median | exceeds max(5%, 2×MAD) — `scripts/bench-compare.sh` convention |
| Null-change (A-vs-A) control | ~0% within noise | any flagged "regression" voids the harness, not the code |

### 1.3 Repeat across ≥ 3 epoch boundaries

The full §1.1 + §1.2 gate runs **once per epoch for ≥ 3 consecutive epochs**,
boundary-crossing included (no restart-at-boundary). Pass = every epoch
window passes independently; one failing epoch fails the qualification.
Additionally, zero leadership/enforcement false-rejects over the ≥ 3
boundaries (the σ-7 Gate 2 shape:
`lode/plan/2026-08-28-sigma7-and-leios-throughput-checklist.md` Track A —
zero over ≥3 boundaries, ~10% pass probability under drift, so any nonzero
is a hard fail, not noise).

### 1.4 Ledger-state-vs-chain-truth comparison across epochs

At each epoch boundary in the ≥ 3-epoch run, diff bean's ledger state
against chain truth (stock cardano-node oracle via `scripts/soak-crosscheck.sh`
+ `make oracle`, the sync-harness §5 precedent):

| Metric | Pass | Fail |
|---|---|---|
| Tip point equality (slot, hash, blockNo) per epoch | exact match | any mismatch |
| UTxO digest equality (stable hash over sorted txin → txout bytes) per epoch | exact match | any mismatch |
| σ-mark per-pool diff vs Mithril-certified CSD per epoch | Σ\|Δ\| = 0 (checklist A2/A3 shape) | any nonzero Δ |

A faster run that computes the wrong ledger is a bug, not a win
(sync-harness §9 rule 1: `"correct": false` invalidates the run).

### 1.5 Correctness coupling (voids any pass)

Every load run carries the end-state assertion: replay/observed adoption
reaches the corpus/chain tip **and** the ledger digest matches. `correct=false`
(or any §1.4 mismatch) voids the run — thresholds are not evaluated on a
void run.

---

## 2. Acceptance criteria per plan phase

- **Phase 0 — Baseline + harness trust.** No-slowdown baseline captured on
  the reference machine (corpus + config pinned, machine record committed per
  baselines README). Null-change test passes (A-vs-A ≈ 0% within noise);
  determinism holds (repeat run lands within reported MAD); timer-on-vs-off
  overhead disclosed. *Accept:* committed baseline JSON + trust-suite green.
  Thresholds in §1 re-pinned or confirmed against this baseline.
- **Phase 1 — Trace emitter (in-repo).** Bean emits the machine-format
  envelope (`at`, `ns`, `data`, `thread`, `host`) — the upstream six-key
  shape MINUS `sev`, deliberately omitted because locli never reads it
  (H05: `CN bench/locli/src/Cardano/Unlog/LogObject.hs:166-330, 446-464`;
  `LocliTraceEmitter` javadoc; `envelopeHasFiveKeysAndNoSev` golden test) —
  for the BlockProp event set (Forged/Noticed/Requested/Fetched/Sending/
  Adopted/Announced with slot, hash, blockNo), with chain-derived fields
  identical across nodes so logs join on (ns, block hash). The production
  follow-seam install (`FullNodeMain.tracedHooks` → `LocliTraceHookup.maybeInstall`)
  is env-gated (`BEAN_LOCLI_TRACE`, a no-op when unset). *Accept:*
  byte-schema test on the envelope + a two-node join test (parsed-JSON
  comparison ignoring `at`/`thread`/`host` — and `sev`, which bean never
  emits; upstream F22 compares ns/data/sev only because upstream always
  prints `sev`).
- **Phase 2 — Workbench wrapper + supervisor (ops/bench repo, not here).**
  Profile → materialize → load → collect orchestration lives outside this
  repository (§3). *Accept (observed from this repo's side):* the wrapper
  consumes only the Phase-1 event stream and committed profiles; no bean
  source change is required to run a new profile.
- **Phase 3 — CDF reduction + report.** A locli-BlockProp-equivalent reducer
  turns collected streams into the §1.1 CDFs with median + spread (MAD) and
  min, refusing unlike-for-like comparisons (bench-compare precedent).
  *Accept:* synthetic-log test (a 20% injected delay is flagged; a 1% noise
  delta passes — the bench-compare §8 item-8 shape) + a report rendering the
  §1 tables.
- **Phase 4 — Qualification.** The ≥ 3-epoch run (§1.3) with per-epoch §1.4
  comparison, all green. *Accept:* report + raw streams archived; any red
  metric names the owning follow-up; no threshold is edited to make red
  green (re-pin only from a new measured baseline with owner sign-off).

---

## 3. Repo-boundary decision

| Piece | Home | Reason |
|---|---|---|
| Trace emitter (structured adoption/lifecycle events, envelope schema) | **In-repo** (`node-observability-api`) | The observability seam is in the artifact family |
| BlockProp-equivalent CDF reducer over bean's own event schema | **In-repo** (test/bench tooling) | Same tier as `bench-compare.sh`: a comparator over our own output |
| Workbench wrapper (profiles, cluster materialization, load orchestration) | **ops/bench repo, not here** | Cluster orchestration is not in the family |
| Supervisor backend (node supervision, cloud/local backends) | **ops/bench repo, not here** | Process/cloud supervision is not in the family |
| Boot launcher / `cardano-node run` compat shim (workbench-style inputs → node argv, per-run staging) | **ops/bench repo, not here** | A cluster-operation entry point like the wrapper; the in-tree `scripts/cardano-node-compat/cardano-node.sh` + `WbBootDryRun*` dry-run are spike-only scaffolding, not the shipped launcher |

**Rule cited** (`AGENTS.md`, Boundary): "Maintain the public node, protocol,
ledger, storage, diagnostics, and fixture artifact family. Add a project only
when it is part of that family; anything else belongs in its own repository."
The trace emitter is diagnostics/observability — inside the family. A
workbench wrapper and a supervisor are cluster-operations projects — outside
it, even though this repository's nodes are what they drive. Concretely:
this repo gains event emission plus a log-reduction check; it must **not**
gain a `bench/` cluster tree, a tx-generator service, backend
orchestration, or a production boot launcher — the launcher that turns
profiles into running nodes lives in the ops/bench repo with the wrapper
and supervisor. `make policy-check` (§4) is the standing guard that the
boundary held.

**Unverified assumptions (no workbench source in this repo):** the exact
upstream profile schema, the supervisor backend interface, and the locli
reducer's input contract are taken from the Tier-1 inventory prose, not from
source; Phase 2 must verify them against the ops/bench repo before depending
on any field.

## F3 ownership (devnet-without-target gap — resolved via peerless fallback)

The old F3 gap ("the dry run blesses a devnet-without-target argv whose real
boot throws `unknown network`") is closed, not by refusal but by making the
peerless shape bootable end to end. Ownership:

- Boot layer (in-repo): `NetworkTarget.resolveOrPeerless` (custom label +
  genesis magic → magic-only target; `resolve` itself still throws, pinned by
  contract F1/F6) with the `BootConfigStage` fallback and the `FollowStage`
  park-instead-of-self-dial.
- Dry-run emission (in-repo spike): `WbBootDryRun` emits
  `--target peerless:<genesis-magic>` when no `--peers` are given (contract
  C3/F3 pin the golden argv).
- Shim emission (in-repo spike): `cardano-node.sh` emits the same
  `peerless:<magic>` form via the ONE translator (`selftest.sh` §23 pins it).
- Peered devnets stay the backend's job: the ops/bench launcher passes
  `--seed HOST:PORT` (shim `--target host:port:magic`) — the dry run emits no
  target there, and the contract A–E gate must stay green.

The conway-sibling tension is resolved the same direction (mirror the real
boot, never refuse what it accepts): `GovernanceBoot.loadConwayGenesis`
treats an absent sibling as unseeded-tracking-off and boots, so the dry run
warns (exit 1) instead of erroring (contract D2 pins the warning).
