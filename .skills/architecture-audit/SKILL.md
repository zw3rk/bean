---
name: architecture-audit
description: >
  Coordinator-driven massively parallel architecture audit for cardano-bean — the
  design sibling of adversarial-audit (defects) and conformance-audit (behavioural
  parity with the Haskell node). Hunts component-design debt across the 18 Gradle
  modules: separation of concerns (ledger rules inside network-protocol handlers,
  policy entangled with mechanism in node-app stages), pure/impure splits (clock,
  randomness, disk, or network inside deterministic consensus/ledger replay
  cores), leaky encapsulation across the declared module graph (reach-arounds
  around scripts/check-dependency-direction.sh, diagnostics-manifest dodges),
  coupling (package cycles, global state as a communication channel), modularity
  misaligned with change axes, and state ownership split across stages and
  threads. Reads lode/decisions/ ADRs and config/architecture/ baselines as the
  deliberate-decision contract; worker scouts sweep per-module with a
  harm-or-drop evidence bar, senior-reviewer validators refute via
  deliberate-boundary, framework-imposed, FFM-memory-surface, and perf-contract
  classes, and confirmed findings land in the ARCHITECTURE.md table. Use whenever
  the user asks for an architecture audit, component design review,
  separation-of-concerns or pure/impure split review, modularity or dependency
  audit, or a clean-design pass.
---

# Architecture Audit

Run the three-wave adversarial structure — scouts (cheap, wide) → validators
(expensive, deep) → coordinator double-verification — aimed at **component
design**. The family question set: does it work? (`/adversarial-audit`) — does it
match the Haskell node? (`/conformance-audit`) — honest cost? (PERF.md) — and
here: **do the components keep their promises?**

Bean has no `module-info.java` and no JPMS. The declared architecture contract is
machinery this repo already maintains, and it hands you evidence for free:

- **`settings.gradle.kts` + each module's `build.gradle.kts`** — the real module
  graph: 18 projects (`bean-platform`, `benchmark`, `cbor`, `consensus`,
  `crypto`, `crypto-ffi-sodium`, `ledger-byron`, `ledger-conway`,
  `ledger-dijkstra`, `network-mux`, `network-protocols`, `node-app`,
  `node-diagnostics`, `node-diffusion`, `node-observability-api`, `plutus-uplc`,
  `storage`, `testkit`), package prefix `com.zw3rk.bean`.
- **`scripts/check-dependency-direction.sh`** — the ADR-0009 gate. It derives the
  project set from `settings.gradle.kts`, layers and `forbidden_targets` from
  `config/architecture/module-layers.tsv`, and the publication split from
  `config/architecture/zw3rk-artifact-family.tsv`; parses every
  `project(":x")` occurrence in each `build.gradle.kts`; and enforces R1–R9:
  the three authority files cannot drift (every project has exactly one layer
  row; family and layer tables agree on publication in both directions), every
  production edge descends strictly `layer(from) > layer(to)`, no published
  module depends on a local-only module in production, a platform project
  declares no edges, per-project forbidden targets hold in ANY scope (the
  ledgers must never depend on `crypto-ffi-sodium`), the combined
  production+test graph is acyclic, and a bare `project(":x")` reference must
  also be a declared dependency. `--print-edges` prints the real edge list.
- **`scripts/check-native-access.sh`** — the ADR-0008 FFM boundary:
  `--enable-native-access` confined to `{crypto-ffi-sodium, plutus-uplc,
  storage, node-app, node-diagnostics, benchmark}`, no blanket grant in
  buildSrc, and a source-side scan forbidding `java.lang.foreign.Linker`/
  `SymbolLookup`/`System.load*` outside that set plus `node-diffusion`
  (its `ProcessMemory.java` rusage downcall is runner-granted).
- **The diagnostics trio** — `check-node-diagnostics-supported-api.sh` (the
  external facade allowlist vs the checked-in consumer fixture),
  `check-node-diagnostics-internal-consumers.sh` (node-app's real coupling —
  imports AND fully-qualified uses — diffed against its manifest in both
  directions), `check-node-diagnostics-type-visibility.sh` (every public type
  accounted for in one of three manifests; nothing outside may name
  `…diagnostics.internal.`).
- **`config/architecture/` baselines** — `module-layers.tsv`,
  `zw3rk-artifact-family.tsv`, `bean-provider-api.tsv`,
  `crypto-sodium-consumers.txt`, `zw3rk-node-runtime-allowed-modules.tsv`, the
  `node-diagnostics-*` lists. A row in one of these files is a decided fact.
- **`make boundary-check`** — the runnable gate that wires the above together
  (the three analyzers are read-only over tracked files; you may also run them
  directly). There are no Nix-dev-shell targets — do not invent them.

The hazard specific to this audit: **vague complaint noise**. Architecture
reviews drown in aesthetics ("this feels coupled", "too many layers"). Two gates
do the work:

1. **Closed taxonomy** — a finding must be one of the six categories below.
2. **Harm-or-drop** — every finding names the **two tangled
   concerns/components**, the violated dependency direction (against the layer
   table or a manifest), and the **concrete harm**: a test that needs mocks it
   shouldn't, two concerns that always change together (git history proves it),
   replay-divergence risk from hidden impurity, a circular initialization,
   shared mutable state across stage/thread lines. "Not pretty" is not harm.
   Every finding carries an AFTER sketch: who owns what, what moves where, what
   interface appears.

Constitution (AGENTS.md): this audit is BUILD-mode read-only over sources plus a
docs-only commit. Tests and conformance fixtures are data — never edit them to
make a finding go away, and never weaken a semantic check to accept a candidate.
Master carries concurrent writer pipelines: re-read every tracker immediately
before patching.

Invocation forms:

- `/architecture-audit` — whole repo main sources.
- `/architecture-audit <scope>` — one module/subtree.
- `/architecture-audit <scope> category=<ID>[,<ID>]` — restrict to categories.

Roles (engine split, user ruling 2026-11-21: bulk recall → muse, senior
judgment → GLM):

| Role | Engine |
|---|---|
| Scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Validator | `senior-reviewer` agent (GLM-5.3 @ max) |

Engine gate: `command -v muse` (scout wave runs headless); validator agent
`senior-reviewer` still maps to GLM-5.3 @ max — probe one cheap scout before
any provider switch, never launch a wave blind.

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` (~1,200 files).
  Exclude `lode/` (it is the baseline, not the target), vendored or residue
  trees, and the `architecture-tests/external-consumer-node-diagnostics` fixture
  (gate data — read it, never file against it). Test sources are outside the
  glob; read them for blast radius, never file findings against them.
- **Audit tag**: default `arch-audit-YYYY-MM-DD`.

## Categories — the closed taxonomy

| ID | Finding is | Never a finding |
|---|---|---|
| `SEPARATION` | Two unrelated concerns in one component: ledger acceptance rules inside a network-protocols handler, fee/admission policy inside diffusion callbacks, consensus decisions inside a storage sink, codec byte details in consensus. | Co-location of genuinely one concern under two names (see FALSE-BOUNDARY, Step 4). |
| `PURE-IMPURE` | Deterministic core entangled with the world: clock reads, randomness, disk/network I/O, or logging of state *inside* consensus/ledger/codec logic where it would make replay diverge (the replay harnesses under `node-app/…/node/replay/` and `conformance/testing.goal` are the oracle); impurity hidden below a pure-looking API; consensus naming native crypto directly instead of the pure-JVM seams (ADR-0009's ServiceLoader seam). Do not assume a pure-core ADR exists — check `lode/decisions/` for what IS decided and cite the real number; anchor to the replay-divergence harm. | Pure plumbing at the shell (node-app wiring, CLI, servers, the replay mains themselves) — impurity there is the design. |
| `ENCAPSULATION` | Internals reachable across component lines: node-app consuming a node-diagnostics type not on `node-diagnostics-internal-consumers.txt` (the fully-qualified-name dodge is precedented — a clashing simple name hid a 21st coupled type), anything outside node-diagnostics naming `…diagnostics.internal.`, getters handing out live internal collections, reflection or classpath tricks that invert the declared layer order. Reach-arounds around `check-dependency-direction.sh`'s declared graph are the strongest findings. | Deliberate, manifest-listed consumption; the runtime-only `crypto-ffi-sodium` edge from consensus (decided). |
| `COUPLING` | Package cycles; a low-layer module (cbor/storage layer 0, network-mux layer 1) knowing its caller's types (ledger, consensus); global/static state as a communication channel between node-app stages; direct fan-out to N components where an observer/event seam (`node-observability-api`) is the declared mechanism. | A straight descending edge the layer table draws. |
| `MODULARITY` | Boundaries misaligned with change axes (one conceptual change always spans two modules — verify in git history); dead pass-through layers adding no behavior; era seams that force touching every era for one change (ADR-0012's era-agnostic premise); build edges nothing justifies. | Insulation layers that exist for FFM/version/perf isolation — boundaries are sometimes the product. |
| `STATE-OWNERSHIP` | The same fact stored in two components requiring sync (ledger state vs consensus runtime trackers vs storage); state owned by a component that never reads it; state crossing stage/thread lines (ConsensusScheduler, diffusion, pruner, shutdown hooks) without an owner — per the composition-root map from Step 1. | Derived caches with a clear owner and invalidation. |

## Severity

Architecture findings cap at **HIGH** — they are structural, not immediately
behavioral; if the weakness already misbehaves, that behaviour is a defect
(DEFECTS.md wins on the same lines) and the architecture entry records only the
structure that let it happen.

- **HIGH** — hidden impurity inside the consensus/ledger replay path
  (replay-divergence risk); trust-boundary crossings (peer bytes reaching ledger
  rules without the network-protocols/codec validation layer between); shared
  mutable state across stage/thread boundaries; reach-arounds that invert the
  declared layer order in ways the dependency-direction gate cannot see.
- **MEDIUM** — clear single-category violation with a bounded refactor.
- **LOW** — local wiring cleanups, manifest/export-list tightening.

Boundary with TODO.md: a fix that is a type-level sketch *inside* one component
is a TODO.md follow-up; architecture is *across* component/module lines. If the
fix moves ownership or boundaries → ARCHITECTURE.md.

## Step 0 — Recon

- Per-module line counts:
  ```
  git ls-files '*/src/main/java/*.java' | xargs wc -l \
    | awk 'NF==2 {split($2,a,"/"); lines[a[1]] += $1} END {for (m in lines) printf "%7d %s\n", lines[m], m}' | sort -rn
  ```
- Check the agent definitions still map (see Roles); probe before switching.
- Read the deliberate-decision baseline: every ADR present in `lode/decisions/`
  (0000–0042 with gaps), plus the `config/architecture/` tables and manifests.
  ADR-0040 and ADR-0041 are **deliberately unretained** (private downstream
  repos; readable via `git show ee45c36b1^:lode/decisions/0040-three-owner-repository-boundary.md`)
  — their absence is never drift, and the other gaps (0011 lives on the in-flight
  bean-wallet branch, per ADR-0012's header note) are not drift either. There is
  no `lode/architecture/` here; the boundary scripts and `config/architecture/`
  baselines are its nearest equivalent. An ADR-decided boundary is a non-finding
  unless the finding falsifies the ADR's premise — in which case say which
  premise. Where code and the baselines disagree, that disagreement is itself a
  finding (one of them rotted).
- Read ARCHITECTURE.md (may not exist yet — first run creates it), then
  DEFECTS.md, GLM-DEFECTS.md, DEFECTS.done.md as dedupe baselines. These files
  are huge (DEFECTS.md is ~956KB, 600+ open items): never open them whole —
  read the head and grep scoped.

## Step 1 — Derive the structure surface

The conformance audit derives a behaviour surface from the reference; here,
derive the **structure surface** from the repo itself:

1. The module dependency graph: `settings.gradle.kts` includes + each module's
   `build.gradle.kts` dependencies, cross-checked against
   `scripts/check-dependency-direction.sh --print-edges` and
   `config/architecture/module-layers.tsv` (storage/cbor/crypto/
   node-observability-api/bean-platform at layer 0 … node-diagnostics 5,
   node-app 6, benchmark 7). A hand-derived edge the table forbids — or a table
   row nothing implements — is a pre-finding.
2. The actor/component map from the composition root:
   `node-app/src/main/java/com/zw3rk/bean/node/Main.java` and `FullNodeMain.java`.
   Read them; you should find (verify, don't trust) Main's follow path
   (NetworkTarget, VolatileDb, ChainDb/ImmutableDb, HistoryRetention pruner
   thread, follow-shutdown hook, NodeFollower, LeiosFollowMain delegation) and
   FullNodeMain's staged boot — BootConfigStage → StorageStage →
   LocalServicesStage (NodeToClientServer, LocalStateQueryDispatcher) →
   ServeStage (RelayServer, MempoolTxConsumer, ConsumerTrackingChainReader,
   LoggingChainReader) → LedgerStage → ProductionStage, plus EgressWiring,
   DiffusionWiring/DiffusionTracker, ConsensusScheduler, forge-gate objects,
   BootHooks, NodeFatal, and the replay entry points (`replay/GenesisReplayMain`,
   `GenesisStakingReplayMain`, `MultiEraReplay`, `ImportFoldSpanMain`, …).
   Which threads exist, who constructs whom, what channels connect them.
3. Cross-check both against the layer table and `config/architecture/`; every
   mismatch is a pre-finding for Step 3.

This map seeds every scout's HINTS so "deviation from the declared design" is
checkable, not vibes. Keep it in the audit scratch; persist it only if the user
wants it in `lode/`.

## Step 2 — Scout wave (muse headless scouts)

Batch **by module, not package** — a scout needs the whole module to judge
coupling; up to ~4,000 lines per batch, split by package with the map in HINTS
when larger (ledger-conway and node-app will split). Add one dedicated
**boundary scout** over all `build.gradle.kts` files + the composition root +
the diagnostics manifests (the dependency skeleton, ~1 batch). Launch all scouts
in one message.

```
READ-ONLY architecture audit scout. Repo: cardano-bean at <repo>. You must NOT
create/modify/delete any file and must NOT run builds or tests — static code
reading plus grep only.

Step 1: Read <repo>/ARCHITECTURE.md if present (never re-report its entries) and
skim the decided baseline for your module: <1-3 pointers: ADR numbers,
config/architecture/ rows, layer-table lines>. A decided boundary is a
non-finding unless you can falsify the deciding premise — then say which premise.
Step 2: Read EVERY file in your scope fully, with this component map:
<map: modules + layers, composition-root stages/threads, dependency edges
relevant to the batch>
Hunt findings ONLY in these categories:
  SEPARATION      — two unrelated concerns in one component; ledger rules in
                    transport/codec handlers; policy inside mechanism.
  PURE-IMPURE     — clock/randomness/IO/logging-of-state inside deterministic
                    consensus/ledger/codec cores (replay divergence is the
                    harm); impurity hidden below a pure-looking API; native
                    crypto named where the pure-JVM seam was decided.
  ENCAPSULATION   — internals reachable across component lines; manifest-listed
                    surfaces dodged via fully-qualified names; live internals
                    handed out via getters; reach-arounds around the declared
                    Gradle graph.
  COUPLING        — package cycles; low-layer modules knowing caller types;
                    fan-out where an observer/event seam is the declared
                    mechanism; global state as a communication channel.
  MODULARITY      — boundaries misaligned with change axes; dead pass-through
                    layers; build edges nothing justifies.
  STATE-OWNERSHIP — one fact stored in two components; state without a reader;
                    state crossing stage/thread lines without an owner.
Step 3: For each candidate verify the bar: (a) name its category; (b) name the
TWO tangled concerns/components precisely; (c) HARM — the concrete blocked test,
forced mock, git-history change coupling (git log --oneline -- <files>),
replay-divergence risk, or circular init; (d) AFTER — the ownership sketch: who
owns what, what moves, what interface appears; (e) re-read cited lines, confirm
current line numbers — cite a single line, not a range. If you cannot name the
harm, drop it.

SCOUT <id>. SCOPE (read all): <files>.
HINTS: <map edges + 2-4 batch-specific pointers: ADR clauses, module-layers.tsv
rows, diagnostics manifest lines, known stage/thread boundaries.>

REPORT FORMAT — final message contains ONLY candidates (max 8, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: SEPARATION|PURE-IMPURE|ENCAPSULATION|COUPLING|MODULARITY|STATE-OWNERSHIP
SEVERITY: HIGH|MEDIUM|LOW
CLAIM: <one sentence>
CONCERNS: <the two concerns/components tangled>
HARM: <the concrete harm>
EVIDENCE: <2-4 sentences with short exact quotes; cite build.gradle.kts lines and
config/architecture/ rows where they are the contract>
AFTER: <ownership/interface sketch>
If nothing clears the bar output exactly: NO CANDIDATES. Layer-counting
aesthetics, naming tastes, and rewrites-without-a-harm are not findings.
```

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).

## Step 3 — Merge scout output

- A boundary finding surfaces from both sides (component A's scout and
  component B's scout both smell the tangle) — merge into one candidate with
  both sides quoted.
- Add Step 1's code-vs-baseline mismatches as candidates.
- Dedupe against the defect trackers with a scoped grep digest per candidate —
  `grep -n -i -E '<2-3 keywords from the claim>' DEFECTS.md GLM-DEFECTS.md` —
  and drop `path:line` collisions with open entries; the defect wins. Scouts
  WILL rediscover open defects; this digest is load-bearing.
- Drop restatements of ARCHITECTURE.md entries.
- Group survivors into validator batches of ≤8 by module pair.

## Step 4 — Validator wave (senior-reviewer agents)

Launch all validators in one message. Template:

```
You are the final-gate VALIDATOR for an architecture audit of cardano-bean at
<repo>. READ-ONLY: no file edits, no builds/tests; static reading plus grep only.

Below are N architecture candidates reported by a scout. For EACH, independently:
(1) open every cited site (including any build.gradle.kts line or
config/architecture/ row) and confirm quotes; (2) re-derive the harm yourself —
is the mocked test really required, does git history really show the two
concerns changing together (git log --oneline -- <files>), is the impurity
really on the deterministic replay path?; (3) judge the AFTER sketch: does the
target ownership compile with config/architecture/module-layers.tsv, or does it
demand a module-graph rewrite?; (4) try hard to REFUTE it with these classes:
- DELIBERATE-BOUNDARY: an ADR in lode/decisions/ or a config/architecture/
  baseline decided this shape — open the document and cite it. ADR-0040/0041
  are deliberately unretained (read via `git show ee45c36b1^:lode/decisions/…`);
  their absence is never drift. Only a falsified premise reopens a decision.
- FRAMEWORK-IMPOSED: the shape is forced by the runtime/build tool (Gradle
  configuration semantics, ServiceLoader provider discovery, JUnit platform,
  jextract layouts).
- HARMLESS-PASS-THROUGH: the extra layer is insulation (FFM/version/perf
  isolation — e.g. the pure-JVM crypto seams with runtime-only
  crypto-ffi-sodium) — boundaries are sometimes the product.
- FALSE-BOUNDARY: the "two components" are one concept; merging, not
  separating, wins.
- PERF-CONTRACT: the purity split or indirection costs a hot-path crossing;
  PERF.md arbitrates that path — confirm there, not here.
- FFM-MEMORY-SURFACE: the ownership shape is dictated by FFM Arena/
  MemorySegment lifetimes (crypto-ffi-sodium downcalls per ADR-0003; storage's
  mmap per ADR-0006/0010, ADR-0024 growable off-heap maps).
- QUALITY-REFILE: the fix is a type-level sketch inside one component — re-file
  as a TODO.md follow-up; verdict QUALITY-REFILE.
- DESIGN-LEVEL: real harm but the fix exceeds a refactor (module-graph rewrite)
  — keep the verdict, mark design-level (feeds an ADR draft, not the fix wave).
- TEST-LOCK: the only fix path edits tests or conformance fixtures (data here,
  untouchable without authorization) — keep verdict, mark tests-pinned.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED | QUALITY-REFILE
FILE: <final path>:<line> (a single line number)
CATEGORY: <final>
SEVERITY: <final HIGH|MEDIUM|LOW>
TRACKER-ROW: `| — | confirmed | <SEVERITY> | <CATEGORY> | <one-sentence finding> | \`<path>:<LINE>\` |`
(omit for REFUTED; for QUALITY-REFILE output a TODO.md follow-up bullet instead)
REASON: 2-4 sentences quoting decisive code or the deciding ADR/baseline clause.

CANDIDATES:
<paste candidates verbatim>
```

Severity calibration to restate if a validator drifts: replay-determinism and
trust-boundary findings are the HIGHs; anything whose harm requires a
hypothetical future feature caps at MEDIUM.

## Step 5 — Coordinator double-verification

1. **Personally read** the decisive region of every HIGH — both sides of the
   tangle, plus the deciding ADR clause or baseline row where one exists.
2. **Machine-verify every anchor** (scratch file outside the repo, e.g.
   `/tmp/<tag>_block.md`, holding the final table rows with ids assigned):
   ```
   awk -F'|' '$7 ~ /\.java:/ {loc=$7; gsub(/[` ]/, "", loc); split(loc, a, ":");
       print a[1], a[2]}' /tmp/<tag>_block.md | sort -u \
     | while read -r f ln; do awk -v ln="$ln" 'NR==ln' "$f" | grep -q . || echo "MISSING $f:$ln"; done
   ```
   Zero MISSING is the bar.
3. Spot-check one harm claim per module: open the mocked test, run the
   `git log --oneline -- <both files>` change-coupling check, trace the impurity
   to the deterministic entry point, or re-run
   `scripts/check-dependency-direction.sh --print-edges` for a graph claim. A
   failed spot check re-opens the batch.
4. Re-run dedupe within the block.

## Step 6 — Land in ARCHITECTURE.md

Maintain a root `ARCHITECTURE.md` — create on first run with a one-line header
naming the format and pointing at the category set. BEAN TABLE FORMAT (same
idiom as DEFECTS.md):

`| Id | Status | Severity | Category | Finding | Location |`

Statuses: `confirmed` / `disputed` / `refuted` / `not verified`, plus `done`
for resolved rows (they stay in place — family trackers have no `.done`
split). Ids use the fixed tracker prefix `AR` + running number (AR1, AR2, …),
continuing across passes — never single letters (DEFECTS.md burned them) and
never a per-tag prefix (`(discovered in <tag>)` in the Finding cell
identifies the pass). The coordinator assigns ids to the validator rows at
landing.
Append the block under existing entries, exact row form:

`| <Id> | confirmed | <SEVERITY> | <CATEGORY> | <one-sentence finding> | \`path/to/File.java:LINE\` |`

Master carries concurrent writer pipelines: immediately before patching, re-read
ARCHITECTURE.md, DEFECTS.md, GLM-DEFECTS.md, TODO.md, and PERF.md — a stale read
lands on top of someone else's wave.

Commit: `docs(architecture): record <tag> <scope> architecture audit findings`
— signed, author and committer `Moritz Angermann <moritz@zw3rk.com>`, and NO
Co-authored-by / Signed-off-by / Generated-with trailers
(`scripts/check-commit-trailers.sh` refuses them). Body carries counts per
category, refutation stats, design-level and tests-pinned markers, and any
TODO.md follow-ups forwarded.

## Step 7 — Fix wave (offer, don't assume)

Two tracks, both offered, never assumed:

- **Refactor track**: bounded entries grouped by module pair, dispatched
  concurrently as `refactor(<module>): …` commits referencing the
  ARCHITECTURE.md id — compiling, affected smoke/regression checks green,
  tests and conformance fixtures untouched (they are data); tests-pinned
  entries wait for explicit user authorization. Re-read each file before every
  patch (concurrent writers). Coordinator diffs every fix against its AFTER
  sketch.
- **ADR track**: design-level entries get an ADR draft in `lode/decisions/`
  (next free number — several are absent: 0011 is taken by the in-flight
  bean-wallet branch, 0040/0041 are deliberately unretained; never reuse a
  number and never cite the gaps as drift) laying out the target ownership and
  migration slices, for the user to accept — architecture rewrites are
  decisions, not chores.

Behaviour is the boundary: a fix that would change observable behaviour is a
defect in disguise — re-file to DEFECTS.md.

## Lessons that keep this honest

- **Vague complaint noise is the failure mode.** Harm-or-drop is the whole
  game: a finding that cannot name its harm is an aesthetic, and aesthetics do
  not reach the tracker.
- **ADR + baselines are the baseline, not the target.** Decided boundaries
  stand unless their premise is falsified — and code-vs-baseline disagreement
  is itself a finding, because one of the two has rotted.
- **The boundary-check scripts are free evidence.** `module-layers.tsv` +
  `scripts/check-dependency-direction.sh` declare the graph; reach-arounds
  around it (fully-qualified names dodging a diagnostics manifest — the
  name-clash precedent — reflection, undeclared classpath edges, the R9
  bare-reference dodge) are the strongest ENCAPSULATION findings because they
  are machine-checkable. The analyzers are read-only; run them directly.
- **Hidden impurity is the HIGH that matters most here.** Bean has no single
  pure-core ADR you may assume — but the harm is concrete anyway: the replay
  harnesses (`GenesisReplayMain`, `MultiEraReplay`, …) and
  `conformance/testing.goal` are the oracle, and a clock read or randomness
  draw on that path makes bean's replay diverge from the Haskell node. If an
  ADR does decide the boundary (ADR-0008 native confinement, ADR-0009
  consensus extraction), cite the real number.
- **Purity has a price and PERF.md arbitrates it.** Every boundary the design
  adds is a crossing the hot path pays; when purity and cost collide, the
  measurement decides, not the doctrine.
- **Stage/thread boundaries are concurrency boundaries.** STATE-OWNERSHIP
  across FullNodeMain's stages is a defect incubator — today's sync bug is
  yesterday's architecture finding.
- **Grep the plans before trusting a boundary complaint.** `lode/plan/` and
  `conformance/testing.goal` record designed-but-unwired work — grep both
  before filing "constructed but never driven". And expect scouts to rediscover
  open DEFECTS.md entries; the scoped-grep dedupe digest is load-bearing and
  the defect wins.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.

Provenance: ported from redeye's `architecture-audit` skill (wave structure,
harm-or-drop bar, six-category taxonomy, refutation classes, ADR-track/design
discipline). Redeye calibration: first run arch-audit-2026-11-19, commit
4115b19 — 25 scouts → 149 candidates → 104 entries (19 HIGH/50 MEDIUM/35 LOW),
11 quality refiles, 8 refuted, and 33% of the refutable pool was
DELIBERATE-BOUNDARY. Those are redeye numbers, not bean numbers: bean
calibration is pending (no run yet). The module list, layer numbering, script
behaviors, and composition-root inventory above were verified against this
repo on 2026-11-21; re-verify before relying on them after heavy churn.
