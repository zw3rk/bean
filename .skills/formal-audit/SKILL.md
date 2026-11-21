---
name: formal-audit
description: >
  Coordinator-driven formal-verification audit for cardano-bean. Surveys the
  node for components whose promises tests cannot check — concurrency
  interleavings, protocol orderings, reorg and era-transition state machines,
  trust-boundary CBOR parser totality, Praos clock logic — ranks
  formalization targets by a warrant-or-drop gate (promise + harm +
  why-tests-miss + tractability + anchor), then builds executable Lean 4
  models of the selected components, performs bounded model checking in Lean
  over finitized instances, and checks the code against the model by trace
  conformance (a scratch jshell harness over the built Gradle jars extracts
  real event traces; the Lean model must accept them; model counterexamples
  are replayed against the code). Verification-gap findings land in FORMAL.md;
  behavioural divergences found during checking land in DEFECTS.md. Use
  whenever the user asks to formalize components, model check protocols or
  state machines, suggest what to formalize, prove invariants, asks "can we
  verify this in Lean", mentions TLA+/model checking/trace conformance/bounded
  model checking, or wants the untestable-by-testing surfaces audited (chain
  selection, reorg, hard-fork transitions, mempool, CBOR decoding, slot
  timing).
---

# Formal Audit

Run the audit wave structure — scouts (cheap, wide) → validators (expensive,
deep) → coordinator double-verification — aimed at **what testing cannot
reach**, then go where no tracker goes: *build* the model. Bean's existing
trackers already answer sibling questions — DEFECTS.md/GLM-DEFECTS.md (does it
work?), `conformance/vectors/` (does it match upstream?), PERF PF rows (what
does it cost?) — and this audit asks: **every case in a stated scope, not the
cases someone thought to write a test for.**

A test checks the cases that were written down. Formal verification checks
every case in a stated scope: every order of steps in a model, every input
up to a bound, every interleaving. This audit finds where that matters most
in cardano-bean, formalizes it in Lean 4, checks the model exhaustively, and
checks the code against the model.

**The honest framing about Lean** (state it in every report): Lean 4 is a
proof assistant, not a model checker. What we do here is *bounded model
checking by computation* — a computable step relation over finitized
instances (3 peers, bounded chain-sync windows, small mempools, the
byron/conway/dijkstra era triple), explored exhaustively by evaluation —
plus Lean's two real edges over a throwaway checker: the same artifact grows
into full inductive invariant *proofs*
(`theorem inv_holds : ∀ s, reachable s → inv s`), and the model is
*executable*, so it can replay the real code's traces. If a property is
pure event-ordering and someone offers TLA+/TLC, that can be cheaper —
note it in the entry — but Lean is this repo's mandated default (the
user's direction; also the only tool here that scales from check to
proof).

**Modeling quality bar** (adopted from poteto's pstack
`create-formal-verification-skill` — keep every clause):

- **True to the code** — every model step is one indivisible step in the
  code, with a named code location; names come from bean's code
  (`com.zw3rk.bean.*`), never invented.
- **Able to fail** — a check never seen failing proves nothing: mutate one
  guard (model or code) and show the checker fires, then revert.
- **Findings stay findings** — never weaken the property or model to make
  it pass; report the counterexample in the code's terms.
- **Honest about scope** — state bounds and assumptions; a pass covers the
  finitized model, not the whole node.
- **Readable without the tool** — property and harm each in one plain
  sentence; counterexamples as short step sequences in the code's words.
- **Cheap to rerun** — one `lake` command, pinned `lean-toolchain`, run in
  seconds.
- **Kept in step with the code** — each model header records covered
  files + the sync commit it was last confirmed against.

The hazard specific to this audit: **formalization theater** — elegant
models of easy components nobody relies on, and "verification" that can't
fail. Two gates do the work:

1. **Warrant-or-drop** — a target must show (a) a *promise* in one plain
   sentence, (b) the *harm* if it breaks (fork, liveness halt, soundness,
   corruption), (c) *why tests miss it* (interleaving, ordering,
   bound-dependence, adversarial input shaping — an interleaving a
   deterministic test cannot schedule), (d) *tractability* (finitized
   state sketch: variables, events, bounds), (e) a *criticality anchor*
   (DEFECTS.md/GLM-DEFECTS.md cluster, `conformance/adversarial/THREAT-INDEX.md`
   threat class, PERF PF row, or consensus/chain-selection surface;
   an ARCHITECTURE.md is planned but may not exist yet — early runs anchor
   on the other three). Choose the strongest such target, not the easiest
   to verify.
2. **Able-to-fail is checked, not claimed** — the coordinator runs the
   mutation self-test on every model before it counts.

Invocation forms:

- `/formal-audit` — survey whole repo, rank targets, report.
- `/formal-audit <scope>` — survey one module/subtree.
- `/formal-audit <scope> category=<ID>[,<ID>]` — restrict survey categories.
- `/formal-audit model=<Component>` — go straight to the model/check/
  conform phases for one named component (skips the survey).

Roles (verify these agent definitions still map before launching; probe
with one cheap call before any provider switch):

| Role | Engine |
|---|---|
| Survey scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Warrant validator | `senior-reviewer` agent (GLM-5.3 @ max) |
| Model builder | muse-spark-1.3 in a worktree (`muse exec --worktree create`, tracker-remediation pattern; coordinator reviews) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` (~1,200 files
  across the 18 Gradle modules); exclude `lode/` (read it for grounding,
  never as scope), vendored `*.hs`, and residue directories. Tests and
  conformance fixtures are data under the BUILD policy — read-only, never
  edited by this audit.
- **Audit tag**: default `formal-audit-YYYY-MM-DD`.
- **Build models?** The survey + warrant waves are read-only and always
  safe; the model/check/conform waves create the `formal/` Lean project and
  scratch harnesses — confirm with the user before Phase B unless they
  already asked for models (see the Phase B gate below).

## Trackers

- **FORMAL.md does not exist yet** — the first run creates it, in bean table
  format `| Id | Status | Severity | Category | Finding | Location |`.
  Ids: the fixed tracker prefix `FM` + running number (FM1, FM2, …),
  continuing across passes — single letters are burned in DEFECTS.md, and
  `(discovered in <tag>)` in the Finding cell identifies the pass.
  Statuses: `open` (warranted, unmodeled), `modeled` (a Phase B
  model exists — the Finding cell then names `formal/<Component>.lean` and
  its sync commit), `refuted` (warrant failed validation; kept for
  calibration, as DEFECTS.md keeps its refuted rows), `done` (resolved —
  rows stay in place; family trackers have no `.done` split).
  Category holds the taxonomy ID below. Severity is capped at HIGH here.
- **DEFECTS.md** (table `| Id | Status | Severity | Finding | Location |`;
  statuses confirmed/disputed/refuted/not verified): the warrant mine and
  the divergence landing zone. Divergences FOUND by model checking are
  behavioural defects — new rows at defect severities (CRITICAL possible),
  under the run's fresh two-letter prefix (single letters are exhausted by
  the C/N/P/Q/S/A/E/J/L/T/V/M series; ZD/PF/HC show the two-letter
  pattern). Resolved rows move to DEFECTS.done.md — both files are
  git-excluded machine-local trackers (`.git/info/exclude`), so rows never
  ride a commit; a `docs(defects):` record commit (`--allow-empty` when
  only the local rows changed) anchors the pass. **Path note**: DEFECTS.md
  and GLM-DEFECTS.md cite pre-rename `io/iog/cardano/bean/...` paths; the
  current tree is `com/zw3rk/bean/...` — map the prefix when following an
  anchor, and cite current paths in new rows.
- **GLM-DEFECTS.md**: second defect baseline; grep both before warranting
  and cite duplicates as anchors, never as fresh findings.

The boundary rule, tracker-wide: the model is a *reference of our own
making* — code that does what the model forbids is
`candidate-accepts-model-rejects`, the kill shot, and lands in DEFECTS.md;
code that can't produce a trace the model requires is a
liveness/underspecification finding, also DEFECTS.md.

## Categories — the closed taxonomy

| ID | Target is | Never a target |
|---|---|---|
| `STATE-MACHINE` | Implicit FSM sprawl: behavior governed by scattered enum+flags+switch with ordering rules nobody wrote down once — chain selection and the reorg executor (`node-app/.../node/ChainDbReorgExecutor.java`, `ChainSelection.java`, `consensus/.../MultiPeerSelection.java`, `SelectView.java`, `ChainOrder.java`), hard-fork era transitions byron→conway→dijkstra (`consensus/.../runtime/LedgerStateTracker.java`, `network-protocols/.../era/Era.java`, `DijkstraIntake.java`, `ledger-conway/.../HardForkApplyTxErrCodec.java`), mux/protocol handshakes (`network-mux/.../Mux.java`, `MuxChannel.java`, `network-protocols/.../handshake/Handshake.java`), block import pipeline stages (`node-app/.../node/FollowStage.java`, `FoldSinkStage.java`, `FinishStage.java`, `AdoptionSinkCoordinator.java`, `EbFoldingBlockSink.java`; `consensus/.../runtime/BlockSink.java`, `CompositeBlockSink.java`). | Components already driven by an explicit sealed state machine — formalize only if the *transitions'* invariants are untested. |
| `PROTOCOL` | Multi-party message protocols with ordering/liveness assumptions: chain-sync/block-fetch windows and flow control (`network-protocols/.../chainsync/ChainSync*.java`, `blockfetch/BlockFetch*.java`, `FetchInflightBudget.java`, `ByteRateLimiter.java`), tx-submission flow control (`network-protocols/.../txsubmission2/`), diffusion pipelines (`node-diffusion/.../n2n/PipelinedFollow.java`, `ChainSyncPipeline.java`, relay block push), Leios announce/fetch/votes protocols (`network-protocols/.../leios/`). | One-shot parsing logic with no partner (that is `BOUNDARY-PARSER`). |
| `CONCURRENCY` | Interleaving-dependent invariants: import vs diffusion threading (`node-app/.../node/DiffusionWiring.java`, `ConsensusScheduler.java`), check-then-act windows across threads (adoption gates, forge sync), mempool contention (`ledger-conway/.../Mempool.java`, `node-app/.../node/DynamicMempoolCapacity.java`, `MempoolExpiryTicker.java`). | Single-threaded logic (send to a defect pass). |
| `INVARIANT` | Data-structure invariants the code relies on but never states: UTXO/ledger-state deltas across forks (`storage/.../OverlayLayer.java`, `MultiForkUtxo.java`, `RollbackUtxoStore.java`, `LsmUtxoStore.java`), mempool dependency acyclicity (`ledger-conway/.../Mempool.java`), chain-store parent-before-child (`storage/.../ChainDb.java`, `VolatileFragmentStore.java`), immutable-db contiguity and sealing (`storage/.../ImmutableDb.java`, `SealPolicy.java`). | Invariants already asserted at every mutation site with tests targeting them. |
| `BOUNDARY-PARSER` | Trust-boundary decoders whose *totality* matters on peer bytes: the CBOR codec family (`cbor/.../CborDecoder.java`, `StrictCborReader.java`, `TxPartGrammar.java`, `PlutusDataGrammar.java`, `PParamUpdateGrammar.java`), header codecs (`network-protocols/.../chainsync/PraosHeaderCodec.java`). Cross-ref `conformance/vectors/` (cbor, chainsel, fees, governance, ...) and `conformance/JAVA-TRAPS.md` — expect TESTS-REACH to kill many of these; bean's vector corpus is large. Only the totality/scope residue that vectors structurally cannot cover survives here. | Warm-path parsers of already-validated internal data. |
| `CLOCK-TIME` | Protocol-clock logic: Praos slot timing and bounds (`consensus/.../SlotClock.java`, `HeaderSlotBound.java`, `ForgeLoop.java`, `EpochBoundaries.java`), deadline-driven verification and watchdogs (`network-protocols/.../chainsync/ChainSyncTimeouts.java`, `ChainSyncTimeoutEvictions.java`, `node-app/.../node/AdoptStuckWatchdog.java`, `FollowStallWatchdog.java`) — behavior that depends on when, not just what. | Wall-clock logging/metrics. |

(All paths above are repo-relative under `src/main/java`; e.g.
`node-app/.../node/ChainDbReorgExecutor.java` is
`node-app/src/main/java/com/zw3rk/bean/node/ChainDbReorgExecutor.java`.)

## Severity (FORMAL.md entries — verification gaps, capped at HIGH)

- **HIGH** — consensus/chain-selection/reorg/finality surface with a
  DEFECTS.md cluster or fork-relevant ordering rule, currently held up by
  tests alone.
- **MEDIUM** — tractable model with a real promise on an important path.
- **LOW** — worthwhile, not urgent.

## Phase A — Step 0/1: Recon and survey wave

Recon: read the DEFECTS.md preamble and Index table, then **grep the
Location column by component path** to cluster (the file is ~1 MB — grep,
don't page; defect history is the strongest warrant there is — say "cluster
of N defects in <module>"). Skim `conformance/adversarial/THREAT-INDEX.md`
(re-cuts the findings by threat class — its divergence/crash/exhaustion
classes are pre-vetted BOUNDARY-PARSER warrants; the
`sweep-consensus-network.md`/`sweep-ledger.md` sweeps sit beside it). Grep
PERF PF rows (timing logic hints). Read `lode/decisions/` titles for the
architecture's stated seams — 0002 (own cbor/network/storage), 0009 (extract
consensus), 0012 (era-agnostic architecture), 0013/0018 (genesis sync),
0020 (history truncation), 0022/0023/0024 (layered/versioned/growable
storage), 0035 (leios), 0042 (artifact-family acceptance basis); ADR-0040
and ADR-0041 are deliberately unretained — cite by title only, do not hunt
for their files. ARCHITECTURE.md does not exist yet; note that in the first
runs' reports. Check any existing `formal/` models (dedupe + drift). Ops
pre-flight: the survey needs nothing; the model waves need Lean — check
`command -v lake elan` and flag if absent (provisioning Lean via bean's
`flake.nix` is a user decision; the Nix dev shell currently hangs
evaluating and there are no make targets that enter it — do not try).

Survey batching: ~800–2,700 lines per package, one scout per batch, the
whole wave launched in one message. Scout template:

```
READ-ONLY formal-audit survey scout. Repo: cardano-bean. You must NOT create/modify/delete
any file and must NOT run builds or tests — static reading plus grep only.

Step 1: Read <repo>/FORMAL.md if it exists (never re-report its entries) and grep
DEFECTS.md, GLM-DEFECTS.md and the PERF PF rows for locations inside your scope — cite
them as warrants where relevant. NOTE: those trackers cite pre-rename
io/iog/cardano/bean/... paths; the current tree is com/zw3rk/bean/... — map the prefix
before opening files.
Step 2: Read EVERY file in your scope fully. Hunt components whose promises tests
cannot check: concurrency interleavings, protocol message orderings, reorg/import
state machines, trust-boundary CBOR parser totality, Praos clock logic, data-structure
invariants asserted nowhere. Categories: STATE-MACHINE, PROTOCOL, CONCURRENCY,
INVARIANT, BOUNDARY-PARSER, CLOCK-TIME.
Step 3: For each candidate verify the warrant: (a) PROMISE — one plain sentence the
component promises; (b) HARM — fork / liveness halt / soundness / corruption if it
breaks; (c) WHY-TESTS-MISS — the scheduling, ordering, bound, or input-shaping reason
a deterministic test cannot reach the breaking case; (d) STATE — inventory the state
variables and event vocabulary from the code (quote them); (e) MODEL-SHAPE — proposed
finitized states/events/guards and the parameters to bound; (f) TRACTABILITY — rough
state-space estimate at those bounds; (g) ANCHOR — DEFECTS.md/GLM-DEFECTS.md cluster,
THREAT-INDEX.md threat class, PERF PF row, or consensus-surface citation. Choose the
strongest promises, not the easiest to model. Drop anything a test wave or the
conformance vector corpus could cover deterministically.

SCOUT <id>. SCOPE (read all): <files>.
HINTS: <2-4 pointers: known defect clusters, adjacent FORMAL.md entries, era/leios
context from lode/decisions/.>

REPORT FORMAT — final message contains ONLY candidates (max 6, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: STATE-MACHINE|PROTOCOL|CONCURRENCY|INVARIANT|BOUNDARY-PARSER|CLOCK-TIME
SEVERITY: HIGH|MEDIUM|LOW
PROMISE: <one sentence>
HARM: <fork/liveness/soundness/corruption>
WHY-TESTS-MISS: <the interleaving/ordering/bound reason>
STATE: <state variables + events, quoted from code>
MODEL-SHAPE: <finitized states/events/guards + bounds>
ANCHOR: <tracker citation>
If nothing warrants formalization output exactly: NO CANDIDATES. Components that
are merely complex, cold, or already explicitly state-machined are not findings.
```

## Phase A — Step 2/3: Merge + warrant gate (senior validators)

Merge as usual (cross-scout duplicates, anchor collisions). Group into
validator batches of ≤8. Validator template:

```
You are the final-gate WARRANT VALIDATOR for a formal-verification audit of cardano-bean.
READ-ONLY: no file edits, no builds/tests; static reading plus grep only.

Below are N formalization candidates. For EACH, independently: (1) open the cited
code and re-derive the promise, the state inventory, and the harm; (2) try hard to
REFUTE the warrant with these classes:
- TESTS-REACH: a deterministic test wave or the conformance vector corpus
  (conformance/vectors/) can cover the breaking cases at far lower cost — modeling
  is not warranted yet. Expect this to dominate BOUNDARY-PARSER candidates.
- TRIVIAL-STATE: the state space is flat or linear; nothing ordering-dependent.
- INTRACTABLE: no finitized abstraction stays true-to-code within a state space
  Lean can exhaust (say what blows up).
- ALREADY-EXPLICIT: the component already runs an explicit sealed state machine
  whose transition guards are tested.
- NOT-A-PROMISE: no user/protocol-visible harm if broken (grep callers first —
  dead wiring refutes here).
- DUP-FORMAL(FORMAL.md:<id>).
(3) If it survives, rank the PROPERTIES worth checking/proving — safety first,
in one plain sentence each, at most 3; name the finitized parameters.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: WARRANTED | CORRECTED | REFUTED | DUP-FORMAL(FORMAL.md:<id>)
FILE: <final path>:<line>
CATEGORY: <final>
SEVERITY: <final HIGH|MEDIUM|LOW>
PROPERTIES: <1-3 one-sentence properties, priority order>
BOUNDS: <finitized parameters: "3 peers, chain-sync window ≤ 4, mempool ≤ 5 tx">
TRACKER-ROW: | @ | open | <SEVERITY> | <CATEGORY> | <one-sentence promise to
formalize (discovered in <tag>) | `<path>:<line>` |   (@ = id assigned at landing;
omit the row for REFUTED/DUP)
REASON: 2-4 sentences quoting decisive code or the decisive refutation.

CANDIDATES:
<paste candidates verbatim>
```

## Phase A — Step 4/5: Coordinator double-verification, land in FORMAL.md

As per wave discipline: personally read every HIGH's decisive region;
machine-verify anchors with a `sed`/`awk` pass over the tracker tables
(applying the io/iog/cardano/bean → com/zw3rk/bean path map and checking
each cited file:line exists); **re-read all trackers immediately before
patching** — this repo has concurrent writers on separate worktrees
(AGENTS.md), so re-reading is not optional. Create FORMAL.md on first run
with the table header and a preamble recording each pass's tag and id
range;
append TRACKER-ROWs with ids assigned; record refuted warrants as `refuted`
rows (calibration, as DEFECTS.md does). Commit
`docs(formal): record <tag> <scope> formalization targets` — author and
committer `Moritz Angermann <moritz@zw3rk.com>`, signed, no attribution
trailers (`scripts/check-commit-trailers.sh` fails the trail otherwise).
The report ranks the warranted targets and states the honest Lean framing
(above).

## Phase B — Step 6: Model wave (workers, per selected target)

**Gate before scaffolding**: `formal/` is a NEW TOP-LEVEL DIRECTORY in a
repo with an artifact-family boundary (AGENTS.md: add a project only when
it is part of the family). Confirm with the user that a Lean models
project belongs in this repository, then — after adding it — run
`make policy-check` (the repo-shape gate) and treat any failure as
stop-and-ask, not fix-and-continue. Lean itself is provisioned via bean's
`flake.nix` on the user's decision; `lean-toolchain` is pinned to an exact
version (the reproducible-tool rule).

Scaffold once: `formal/` lake project, no Mathlib. One file per component,
`formal/<Component>.lean`, shape:

```lean
/- Model: <Component> — syncs with <rev>
   Covers: <files/functions>  |  Promise: <one plain sentence>
   Bounds: <finitized parameters>  |  Mutation-tested: <date, what was broken> -/
inductive St where ...
inductive Ev where ...
def init : St := ...
def step : St → Ev → Option St := ...   -- None = forbidden transition
def inv : St → Bool                     -- the promise, checkable
def bmc (depth : Nat) : Option (List Ev) -- exhaustive DFS over all events
#eval bmc <depth>                       -- expect none, or a counterexample
def replay (evs : List Ev) : Bool := (evs.foldl (fun s e => s.bind (·.step e)) (some init)).isSome
```

Builder rules: names from bean's code; every `step` case cites its code
location in the header's cover list; state the bounds in the header; run
the **mutation self-test** (delete or invert one guard; `bmc` must produce
a counterexample; record it; revert). Coordinator reviews each model
against the code it claims to mirror — the #1 builder failure is a model
too generous to fail. New files carry the two-line zw3rk/Moritz Angermann
Apache-2.0 header (`config/license-header.txt`); a `/- ... -/` block works
in Lean. Only the coordinator's final full `lake build` gate counts
(concurrent one-file builders each see siblings' broken intermediate
states), and the lakefile must list every model module in its build set
explicitly. Where a builder's finitization notes contradict the warrant,
trust the notes — workers reliably correct warrant details against the
code. Under BUILD, this wave's affected checks are: `lake build`, the
mutation self-test, the conformance harness below, and `make
policy-check` after the directory lands. Format only edited files; never
run repository-wide formatters from a feature worktree.

## Phase B — Step 7: Check + conformance vs the code

- **Bounded model checking**: run `bmc` at the stated bounds and at one
  bound larger; a counterexample is translated step-by-step into the
  code's vocabulary and reported as a spec finding (is the model wrong, or
  did we just find a bug? — do not weaken the model until that is
  answered in writing).
- **Trace conformance (code → model)**: a scratch harness outside the
  repo's test tree — `jshell --class-path` over bean's built Gradle jars;
  never edit tests, they are data under the BUILD policy — drives the real
  component through its states and emits event traces, one `Ev`
  constructor line per event, under `formal/traces/<Component>/`. The
  Lean driver replays every trace: each must be a model execution (code
  refines model). A rejected trace means the code does something the model
  forbids: defect candidate, DEFECTS.md, at defect severity.
- **Witness conformance (model → code)**, where cheap: for model traces
  that end in interesting states (counterexample prefixes, boundary
  states), check the real component accepts the analogous input sequence
  via the same scratch harness.
- Commit models + traces + FORMAL.md ticks as
  `feat(formal): model <Component> (category <ID>, syncs with <rev>)` —
  same author/committer/signing/trailer rules as every landing.

## Phase B — Step 8: Maintain (drift vs bug)

The pstack `maintain-formal-verification-skill` discipline, folded into
incremental passes: each model's sync commit is the drift anchor. When
covered files change after it, re-run trace conformance *before* touching
anything and classify every failure explicitly: **drift-in-verification**
(the code changed intentionally; update the model, move the sync commit
forward) or **bug** (the code broke the promise; DEFECTS.md). Never both
quietly. A `/formal-audit model=<Component>` re-run that changes nothing
moves the sync commit and says so.

## Lessons that keep this honest

- **Formalization theater is the failure mode.** Elegant models of easy
  components; "verified" checks that cannot fail. Warrant-or-drop kills
  the first; the mutation self-test kills the second.
- **Defect history is the strongest warrant.** A cluster of N defects in
  one component is the codebase telling you where exhaustive checking
  pays; start every survey at the DEFECTS.md/GLM-DEFECTS.md clusters, not
  at the prettiest protocol.
- **A model too generous to fail is worse than no model** — it launders
  confidence. The coordinator's model review asks one question first:
  what would this model have to look like for the code to fail it?
- **Trace conformance is the bridge that keeps us honest.** A model that
  never touches the code is prose; the jshell-to-Lean replay is what
  makes "model checking against our code" a claim instead of a mood.
- **Bounds are the honesty budget.** State them in every report; a pass
  at 3 peers and depth 12 is a data point, not a theorem — the theorem
  is the follow-on work Lean uniquely enables.
- **Respect the vector corpus.** Bean's conformance vectors already
  cover a vast decoder surface; BOUNDARY-PARSER candidates that a vector
  could kill are TESTS-REACH refutations, not formal targets — only
  totality residue vectors structurally cannot reach survives.
- **Drift vs bug, decided in writing.** A failing re-check is one or the
  other, never a shrug; the sync commit is what makes the difference
  visible next time.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.
- Nothing in this skill ever touches the Leios testnet producer, its
  wallets, or its pools; if a divergence fix ever would, read
  `lode/runbooks/leios-darwin2-operations.md` first.

Provenance: ported from redeye's `formal-audit` skill (same warrant-or-drop
gate, taxonomy, honest-Lean framing, mutation self-test, trace
conformance, drift-vs-bug maintenance). The modeling quality bar,
mutation self-test, coverage/sync-commit records, and drift-vs-bug
maintenance are adopted from poteto's pstack
(`create-formal-verification-skill`, `maintain-formal-verification-skill`,
`statechart` — backnotprop/pstack, MIT); the Lean framing is carried over
as-is: bounded checking by computation now, inductive proofs later, in
the artifact that also replays real traces. Redeye provenance (2026-11-20
run, full repo): 158 raw candidates → 98 targets landed (50 HIGH / 42
MEDIUM / 6 LOW), 28 refuted (22%), TESTS-REACH the dominant refutation
class (17 of 28; category mix STATE-MACHINE 29 / INVARIANT 19 /
CONCURRENCY 15 / PROTOCOL 14 / BOUNDARY-PARSER 13 / CLOCK-TIME 8).
**Bean calibration is pending**: the first cardano-bean run records its
own counts here — never fabricate bean statistics.
