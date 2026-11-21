---
name: fuzz-audit
description: >
  Coordinator-driven fuzzing audit for cardano-bean — the Bean node and its
  CBOR codecs, cryptography, ledgers, consensus, network protocols, chain
  storage, diagnostics, and fixtures. Bean today has ZERO fuzzing wired
  (tx-fuzzer/ is stale build residue, not in settings.gradle.kts), so this
  audit builds the capability from scratch — which is why the oracle-first
  gate matters most here. Surveys the attack/property surface for fuzzable
  targets — CBOR and mux decoders, handshake payloads, KES/VRF/OPCert and
  Mithril verification over untrusted input, block/header and chain-sync
  handlers, the local node-to-client and wallet-facing surface, immutable-db
  and snapshot loads, and system-level properties over the testkit and
  local-cluster substrate — under an oracle-or-drop gate (untrusted exposure
  + a named oracle + a drivable entry point + seeds), then builds and runs
  campaigns with the tool that fits each surface: Jazzer for coverage-guided
  in-process JVM fuzzing (under strict Gradle dependency verification),
  jqwik stateful property-based sequences for the system layer (jqwik is
  already wired into every module carrying src/propertyTest), and
  differential oracles (the pinned cbor-dataset corpus, NDC reports,
  make catch-up-parity digests). Targets land in FUZZ.md; crashes and
  divergences land in DEFECTS.md with mandatory +/- regression tests. Use
  whenever the user asks about fuzzing, wants fuzz harnesses or campaigns,
  mentions Jazzer, libFuzzer, coverage-guided or property-based fuzzing,
  jqwik, seed corpora, wants the attack surface audited, or asks what we
  should fuzz.
---

# Fuzz Audit

Run a wave structure — scouts (cheap, wide) → validators (expensive, deep)
→ coordinator double-verification — aimed at the **randomizable surface**,
then build and run the campaigns. The question this audit answers:
**what does randomization find that neither tests nor conformance corpora
thought of?**

A test checks cases someone wrote; a conformance corpus checks cases
upstream generated; a fuzzer checks cases nobody imagined, at the cost of
checking them blindly. Blindly is the operative word — which is why this
skill's center of gravity is the **oracle**, not the fuzzer. In a Cardano
node the stakes are concrete: a decoder that accepts a byte the Haskell
node rejects is a potential chain fork (conformance/cbor-dataset/README.md
says exactly this), and a KES/VRF/OPCert check that accepts an invalid
proof is consensus-fatal.

**Bean starts from zero.** No fuzz target, corpus, or harness exists in the
repo — `tx-fuzzer/` is stale build residue (a `build/` dir only, absent
from settings.gradle.kts). Every exposure found is therefore *unwired by
definition*: the audit's product is the target list first, harnesses
second. This is the exposure≠wiring lesson from the source run, expected
at repo scale.

**Tool selection is per-surface** (let the question choose the tool):

| Surface | Tool | Why |
|---|---|---|
| JVM codecs, parsers, handlers (cbor, ledger decoders, network-mux frames, network-protocols handlers) | **Jazzer** (libFuzzer-style, in-process) | Coverage-guided bytecode instrumentation; `FuzzedDataProvider` structure-aware generation; seeds from `conformance/vectors/` |
| System-level scenarios (cluster lifecycle, catch-up, faults, mempool drain) | **jqwik stateful sequences** (in-repo) | The convention plugin (`buildSrc/.../cardano-bean.java-conventions.gradle.kts`) already registers a `propertyTest` suite with `net.jqwik:jqwik:1.8.5` in every module that has `src/propertyTest` sources and wires it into `check` (today only `plutus-uplc` carries them). Generation, shrinking, and seed-exact replay come from jqwik; fresh-state launches come from the local-cluster launcher. No external gym needed — and none exists (Bombadil: not provisioned; jqwik stateful covers its role). |
| Decoder parity with the Haskell reference | **Differential oracles** | The pinned cbor-dataset corpus (bean's decoders vs recorded reference verdicts, `make cbor-dataset-*`), the NDC reports (`make ndc-reports`: cbor-decoding, uplc-conformance, ledger-rules vs pragma-org/node-diversity-conformance), and `make catch-up-parity` digest comparison. Fuzz campaigns feed mutated inputs through the same harnesses — any disagreement is a finding. |
| Native crypto | **No cargo-fuzz** — there is no Rust crate. `crypto-ffi-sodium` is Java FFM over libsodium/blst via jextract (ADR-0003); fuzz it from the JVM through Jazzer driving the FFM entry points. | |

Provisioning rule (repo discipline): tools enter via `flake.nix`, driving
via the Makefile — a fuzz target without a `make fuzz-<name>` entry does
not exist. Two bean-specific guards: (1) Makefile changes are policed by
`make policy-check`'s forbidden-pattern scans — run it after touching the
Makefile; (2) a new `fuzz/` top-level directory is a repo-shape change —
Phase B must confirm with the user first, add harnesses via Gradle wiring
(not a new included project in settings.gradle.kts unless truly needed),
and run `make policy-check` after. Never wire campaigns into `make check`.

**Jazzer and strict dependency verification.** `make check` runs Gradle
with `--dependency-verification strict`, and `gradle/verification-metadata.xml`
has `verify-metadata=true` (jqwik 1.8.5 is already verified there with
sha256+origin). Jazzer (`com.code-intelligence.*`) will fail to resolve
until its components are added to the metadata — checksums at minimum,
keys too if signature verification is later required. Adding dependencies
to the verification metadata is a repo-boundary decision: propose the exact
coordinates and metadata patch to the user; never disable verification,
never add a wildcard trust, and treat absent user sign-off as "report,
don't provision" (the same stance AGENTS.md takes for publication).

The hazard specific to this audit: **fuzzing theater** — campaigns that
run for hours against entry points nothing untrusted can reach, harnesses
whose only oracle is "didn't crash" on code that cannot crash, and seed
corpora of one input. Two gates do the work:

1. **Oracle-or-drop** — every target names (a) its **exposure**: the
   untrusted source (peer wire bytes, tx submitter, local-socket client,
   disk state) or the system-level property; (b) its **oracle**: crash /
   differential (name both sides — never bean-vs-bean, which is circular) /
   invariant assertion / named jqwik property; (c) its **entry point**: the
   exact public API or launch script a harness can drive; (d) its
   **seeds**: where the corpus starts (`conformance/vectors/`, the cached
   cbor-dataset, reject-corpus vectors); (e) why existing tests and
   conformance harnesses miss it (the equivalence partition they don't
   cover).
2. **Bounded and reproducible** — every campaign is time-boxed and
   parallel-count-stated, every crash has a recorded, minimized,
   replayable trace, every corpus is committed bounded — bulk corpora stay
   outside the repo (AGENTS.md forbids committing captures, raw evidence,
   state, and build output; distilled crafted seeds go in, recorded
   gigabytes do not). The cbor-dataset corpus is stricter still: it has NO
   LICENCE, so no dataset file or byte copied from one may ever enter the
   repository — it lives only in the gitignored `.cache/cbor-dataset`, and
   regression vectors derived from it must be hand-built minimal inputs
   citing the sample id.

Invocation forms:

- `/fuzz-audit` — survey whole repo, rank targets, report.
- `/fuzz-audit <scope>` — survey one module/subtree.
- `/fuzz-audit <scope> category=<ID>[,<ID>]` — restrict categories.
- `/fuzz-audit campaign=<Target>` — straight to Phase B for one named target (skips the survey).

Roles (verify these agent definitions still map before launching; probe
with one cheap batch before any provider switch):

| Role | Engine |
|---|---|
| Survey scout | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) |
| Oracle validator | `senior-reviewer` agent (GLM-5.3 @ max) |
| Harness builder | muse-spark-1.3 in a worktree (`muse exec --worktree create`, tracker-remediation pattern; coordinator reviews) |

Inputs (ask only if not inferable):

- **Scope**: default `git ls-files '*/src/main/java/*.java'` across the 18
  modules (bean-platform, benchmark, cbor, consensus, crypto,
  crypto-ffi-sodium, ledger-byron, ledger-conway, ledger-dijkstra,
  network-mux, network-protocols, node-app, node-diagnostics,
  node-diffusion, node-observability-api, plutus-uplc, storage, testkit);
  EXCLUDE vendored `*.hs` (plutus-uplc/conformance), residue dirs
  (`tx-fuzzer/`), and `lode/`. Source is read-only.
- **Audit tag**: default `fuzz-audit-YYYY-MM-DD`.
- **Run campaigns?** The survey/oracle waves are read-only. Phase B builds
  harnesses and runs campaigns — user confirmation required (it adds test
  infrastructure, seeds, Makefile entries, and possibly Jazzer to the
  verification metadata).

## Categories — the closed taxonomy

| ID | Target is | Never a target |
|---|---|---|
| `CODEC` | Peer-wire format decoders: CBOR item/block/tx decoding (cbor, ledger-byron/conway/dijkstra), mux frames (network-mux), handshake/keepalive/tx-submission wire payloads (network-protocols) — where accepting malformed input is the kill shot. | Encoders of data we just produced, parsers of already-validated internal data. |
| `PROOF-VERIFY` | Verification of untrusted proofs/keys/signatures: KES/VRF/OPCert and block-signature checks (consensus HeaderValidator, crypto, crypto-ffi-sodium FFM), Mithril certificate chain / BLS / STM (node-diagnostics mithril, ADR-0014) — invalid-acceptance is consensus-fatal. | Verification of data we signed ourselves this session. |
| `CONSENSUS-MSG` | Block/header/body handlers and sync state machines fed by untrusted sequencing: chain selection and reorg execution (node-app ChainDbReorgExecutor, consensus CandidateFragment), chain-sync/block-fetch request windows, Leios block/certificate decoding paths. | Same handlers driven only by our own node's outputs. |
| `SURFACE` | Bean's non-P2P exposed surface: the local node-to-client socket (node-app N2cWiring/LocalServicesStage, ADR-0007), wallet CLI input (`bean-wallet`/WalletCliMain per the ops runbooks), the `/metrics` HTTP endpoint, and anything else a local untrusted client can reach. node-diagnostics itself is in-process diagnostics plus snapshot/checkpoint sidecar files — not a network endpoint surface; ground the actual exposure per entry. | Diagnostics written only by the node itself; metrics bound to localhost by design (note the binding in the entry instead). |
| `STORAGE` | Deserialization from disk: immutable-db reads and seal/publish paths (storage), chain-store/volatile state loads, ledger checkpoint and snapshot sidecars (node-diagnostics checkpoint/, snapshot/) — corruption and version-skew tolerance. | Fresh writes of current-version data. |
| `SCENARIO` | System-level properties over the testkit + local-cluster substrate: catch-up progress and parity (`make catch-up-parity*`), no unintended fork across restarts, mempool drain under load, fault tolerance (the catch-up-parity variants already exercise body and KES faults and kill-and-resume — that fault-injection pattern is the seed alphabet). | Single-component behavior already covered by the five categories above. |

## Severity and trackers

FUZZ.md does **not exist** — the first run creates it, in the bean table
format:

```
| Id | Status | Severity | Category | Finding | Location |
```

- FUZZ.md ids use the fixed tracker prefix `FZ` + running number (FZ1,
  FZ2, …), continuing across passes — single letters are burned in
  DEFECTS.md, and `(discovered in <tag>)` in the Finding cell identifies
  the pass. FUZZ.md ids live in their own namespace; crash/divergence rows
  that land in DEFECTS.md use that file's convention (the run's fresh
  two-letter prefix).
- Status: `open` (no harness) → `built` (harness exists, mutation-tested)
  → `covered` (one clean campaign run; entry is the coverage record and
  keeps its row). `dropped` for entries refuted later.
- Severity of coverage-gap entries, capped at **HIGH**: HIGH — untrusted
  input reaches a consensus/validity surface with no fuzz coverage and a
  defect-history anchor (DEFECTS.md / GLM-DEFECTS.md cluster — e.g. the
  M5 KES-over-wire-body finding names HeaderValidator), or a system
  property (catch-up/fork) never fuzzed; MEDIUM — exposed surface, drivable
  oracle, bounded effort; LOW — worth fuzzing, not urgent.

Crashes and divergences *found by* campaigns are behavioural: they land in
**DEFECTS.md** (`| Id | Status | Severity | Finding | Location |`;
statuses confirmed/disputed/refuted/not verified; resolved rows move to
DEFECTS.done.md) at defect severities — CRITICAL is possible, because
accept-invalid is the kill shot — with the campaign tag noted in the
finding text and **mandatory +/- regression tests before the fix is called
done** (bean BUILD policy: deliver the slice plus its affected
smoke/regression checks). GLM-DEFECTS.md is the second defect baseline:
dedupe against both before filing.

## Phase A — Survey and oracle waves

Recon: read **DEFECTS.md** and **GLM-DEFECTS.md** (clusters are the
strongest warrants; unfixed consensus/decoder items are prime targets),
`conformance/vectors/` (13 areas: address, cbor, chainsel, fees,
governance, hardfork, mempool, network, praos, rewards, scripts, storage,
utxo — committed and hash-checked by `make conformance-check`; a better
seed bank than most repos have — say so), `conformance/cbor-dataset/`
(pinned corpus, no licence, cache-only), `plutus-uplc/conformance/`
(vendored corpus), the Makefile's `ndc-*`/`catch-up-parity*`/forge/soak
targets, `testkit/` (the conformance fixture substrate), and the relevant
ADRs in `lode/decisions/` (0003 FFM-VRF, 0007 N2C, 0014 Mithril). Ops
pre-flight: jqwik is present by construction; Jazzer is not — check
availability before promising campaigns; absent ⇒ report, don't provision
(the verification-metadata patch and flake entry are user decisions). Do
not enter the nix dev shell via make targets to check anything — it
currently hangs; read files instead.

Survey batching: ~800–2,700 lines of source per scout, per package, one
message. Scout template:

```
READ-ONLY fuzz-audit survey scout. Repo: cardano-bean (<root>). You must NOT
create/modify/delete any file and must NOT run builds or tests — static
reading plus grep only.

Step 1: Read <root>/FUZZ.md if it exists (never re-report its entries); grep
DEFECTS.md and GLM-DEFECTS.md for entries in your scope (defect history is
warrant, cite it).
Step 2: Read EVERY file in your scope fully. Hunt fuzzable targets: peer-wire
decoders, proof/signature verification of untrusted input, consensus message
handlers, the local node-to-client / wallet-facing surface, disk
deserialization, and system-level properties. Categories: CODEC, PROOF-VERIFY,
CONSENSUS-MSG, SURFACE, STORAGE, SCENARIO.
Step 3: For each candidate run a caller census, then verify oracle-or-drop:
(a) EXPOSURE — the untrusted source or system property; (b) ORACLE — crash |
differential (name both sides; never bean-vs-bean) | invariant <name> |
jqwik property <name>; (c) ENTRY — the exact public API or launch script a
harness drives; (d) SEEDS — where the corpus starts; (e) TEST-GAP — the
partition existing tests AND conformance harnesses don't cover. Drop anything
no untrusted party or system property can reach, and anything with no
drivable entry point.

SCOUT <id>. SCOPE (read all): <files>.
HINTS: <2-4 pointers: DEFECTS.md clusters, NDC/cbor-dataset harnesses,
vectors/ areas, launcher knobs.>

REPORT FORMAT — final message contains ONLY candidates (max 6, strongest first):
CANDIDATE <n>
FILE: <repo-relative path>:<line>
CATEGORY: CODEC|PROOF-VERIFY|CONSENSUS-MSG|SURFACE|STORAGE|SCENARIO
SEVERITY: HIGH|MEDIUM|LOW
EXPOSURE: <untrusted source / system property>
ORACLE: <named oracle: crash | differential <A> vs <B> | invariant <name> | property <name>>
ENTRY: <public API / launch script>
SEEDS: <corpus origin>
TEST-GAP: <partition existing tests/corpora miss>
ANCHOR: <DEFECTS.md/GLM-DEFECTS.md cluster / ADR / make target>
If nothing survives the gate output exactly: NO CANDIDATES. Code only we feed,
properties only tests already check, and harnesses with no oracle are not findings.
```

Merge as usual, then the **oracle validation wave** (senior validators,
batches of ≤8):

```
You are the final-gate ORACLE VALIDATOR for a fuzzing audit of cardano-bean.
READ-ONLY: no file edits, no builds/tests; static reading plus grep only.

Below are N fuzz-target candidates. For EACH, independently: (1) open the
cited entry point and confirm it is drivable as claimed (public, reachable,
takes untrusted bytes/events); (2) confirm the exposure — trace the caller
chain from peer wire / local socket / disk / cluster substrate to the entry;
(3) try hard to REFUTE with these classes:
- UNREACHABLE-INPUT: nothing untrusted reaches this code (or only via a
  layer already fuzzed — dedupe to that layer). Remember: NOTHING is fuzzed
  today — "a fuzz harness will exist" is not exposure.
- NO-REAL-ORACLE: the only oracle is crash on code that structurally cannot
  crash, and no differential/invariant/property oracle exists or is worth
  building (say what would be needed).
- ENTRY-NOT-DRIVABLE: the harness cannot reach the code without driving
  private state (tests are off-limits as entries only when the oracle
  becomes self-referential; new test infrastructure is permitted, but say
  what must be built).
- CONFORMANCE-COVERS: an existing harness (cbor-dataset runner, NDC reports,
  ledgerrules fixtures, vectors/ suites, reject corpus) already drives the
  claimed partition deterministically — dedupe to it or mark the campaign
  as an extension of it.
- DUP-DEFECT(DEFECTS.md/GLM-DEFECTS.md id): a tracker row already tracks
  this exact failure — cross-link, don't re-file.
- CIRCULAR-ORACLE: the "differential" compares bean against bean (the same
  code twice). The independent side must be the pinned corpus expectations,
  an NDC scenario, another node, or a recorded reference verdict.
(4) If it survives, judge the harness shape: Jazzer (JVM in-process) |
jqwik stateful (system scenario) | differential runner (which existing
harness it extends) — and name the seed corpus.

OUTPUT (final message only), for each candidate in order:
VERDICT <n>: CONFIRMED | CORRECTED | REFUTED | CONFORMANCE-COVERS(<harness>) | DUP-DEFECT(<id>)
FILE: <final path>:<line>
CATEGORY: <final>
SEVERITY: <final HIGH|MEDIUM|LOW>
TOOL: JAZZER | JQWIK-STATEFUL | DIFFERENTIAL
ORACLE: <final named oracle>
TRACKER-ROW: `| <Id> | open | <SEVERITY> | <CATEGORY> | <one-sentence target description> (discovered in <tag>) | <path>:<LINE> |` (omit for REFUTED/CONFORMANCE-COVERS/DUP-DEFECT)
REASON: 2-4 sentences quoting decisive code.

CANDIDATES:
<paste candidates verbatim>
```

Coordinator double-verification: personally read every HIGH's entry point
and exposure chain; machine-verify anchors (the `sed`/`awk` pass over
cited path:line pairs); **re-read all trackers (DEFECTS.md,
GLM-DEFECTS.md, FUZZ.md) before any patch** — bean's re-read discipline is
stronger than the source repo's, treat it as mandatory; assign FZ ids continuing the fixed series; append rows to **FUZZ.md** (create on first run
with the header above); commit as `docs(fuzz): record <tag> <scope> fuzz
targets`. Commit rules throughout: author and committer are Moritz
Angermann <moritz@zw3rk.com>, commits signed, no attribution trailers
(scripts/check-commit-trailers.sh refuses them), new files carry the
two-line zw3rk/Moritz Apache-2.0 header (scripts/check-license-headers.sh
enforces).

## Phase B — Harness building and campaigns (user confirmation)

With user confirmation, scaffold the fuzz substrate once — a `fuzz/`
top-level dir is a repo-shape change: confirm, wire via Gradle (no new
included project unless truly needed), run `make policy-check` after, and
never wire campaigns into `make check`.

- `fuzz/jazzer/` — one `FuzzTarget.java` per confirmed JVM target:
  `public static void fuzzerTestOneInput(FuzzedDataProvider data)`,
  structure-aware decoding of the wire format, explicit oracle calls
  (assertions; differential dual-run where a pinned corpus applies — feed
  the mutated bytes through the production decoder AND the recorded
  reference expectation). Built and run via the Makefile
  (`make fuzz-<name> [T=300] [P=4]`), Jazzer provisioned by flake and
  admitted through the verification metadata (user decision — see the
  provisioning note above). Seeds from `conformance/vectors/` are
  committable; cbor-dataset bytes are not (no licence — cache only,
  hand-built distilled vectors citing sample ids); committed finds
  distill into `fuzz/jazzer/seeds/` as bounded crafted vectors.
- `fuzz/scenario/` — one stateful property per SCENARIO target, as jqwik
  stateful sequences in the `propertyTest` suite wiring the convention
  plugin already provides. There is no gym: the substrate is the
  local-cluster launcher (`scripts/run-bean-local-cluster.sh` +
  `scripts/run-bean-local-cluster.md`: `start`/`stop`/`status`, `--nodes`,
  `--cluster-dir`/`--genesis-dir`+`--keys`, `--base-port`,
  `--metrics-base-port`, `--run-dir`, `--magic`, `--fresh` vs on-disk
  resume, `--seed`/`--target` topology wiring, trailing bean flags after
  `--` such as `--leios`; per-node `db/`, `node.socket`, pids; no respawn
  — NodeFatal halts stay halted unless the harness restarts them), the
  in-process compositions and fixtures (`testkit/`, node-app compositions
  such as CatchUpParityComposition), and the fault variants
  `catch-up-parity-variants` already demonstrates (body and KES faults,
  kill-and-resume). The concrete action alphabet is **derived by the first
  campaign from what the launcher and testkit actually expose** — do not
  invent actions without evidence; today's grounded set is node
  start/kill/resume, fresh-vs-resume, seed/target rewiring, and tx
  submission over the node socket. Pre/post checks state the invariants
  (catch-up progress after restart, exactly-one-chain-head, mempool
  drains, no NodeFatal text in bounded log tails — read bounded tails
  only, node logs exceed 5 GB). Nondeterminism is handled statistically:
  a failure that survives 3-of-5 confirmations is real, one that doesn't
  is a flake note. Shrinking comes from jqwik; the shrunk action list is
  the recorded trace, and the jqwik seed makes replay exact.
- Every harness carries a header: target, oracle, seeds, sync commit (the
  coverage record; it moves only after a clean re-campaign).

Builder rules: fuzz harnesses are NEW test infrastructure — permitted
within bean's fixture family, but corpus and test additions in Phase B
are gated on the user; never weaken a semantic check to make a harness
pass; crash-only harnesses state so and get differential/invariant
oracles attached when the validator marked one; **a harness that has
never failed gets a mutation self-test** — feed it a known-bad vector
(the testkit RejectCorpus manufactures known-invalid inputs by verdict
class, e.g. `phase1/BadInputsUTxO`, `header/wrong-vrf`; a mutated
vectors/ input or a synthesized one otherwise); it must fire; revert.

Campaign rules: time-boxed and parallel, stated in the run report;
corpora committed bounded (distilled crafted seeds in, bulk out — and
AGENTS.md's capture/raw-evidence/state prohibitions apply to recorded
peer bytes: distill, don't dump); every crash — dedupe by stack
signature, minimize, reproduce from the recorded trace, then a DEFECTS.md
row + +/- regression tests before any fix is claimed done. Differential
divergences follow the conformance rubric: accept-invalid = CRITICAL,
reject-valid = HIGH (a fork either way). Commit harnesses as
`feat(fuzz): <tool> harness for <Target> (oracle <name>)`, findings as
`docs(defects): record <campaign-tag> fuzz findings` (DEFECTS.md is a
git-excluded machine-local file — its rows never ride that commit; the
regression tests are the tracked artifact it carries).

Maintenance: corpora are regression corpora — a re-campaign after touching
covered code must run seeds first (instant regression check of past
crashes); FUZZ.md status advances only when a harness exists, is
mutation-tested, and has run one campaign; the sync commit moves only
after a clean re-campaign.

## Lessons that keep this honest

- **The oracle is the skill; the fuzzer is the engine.** "Didn't crash"
  is an oracle only where crashes are possible and meaningful — name the
  oracle or drop the target. Differential oracles (pinned corpus, NDC,
  catch-up digests) turn blind campaigns into parity machines.
- **Fuzzing theater is the failure mode.** Hours against code no peer can
  reach; seeds of one input; harnesses that can't fail. Exposure chains
  and mutation self-tests kill all three.
- **Seeds are half the value — and bean is rich.** `conformance/vectors/`
  (13 committed, hash-checked areas) plus the pinned corpora put past the
  shallow bugs in minutes; a fuzzer starting from zeros finds what zeros
  find. The no-licence cbor-dataset is the one seed bank that must stay
  out of the repo.
- **The cluster substrate is the system oracle.** Restart/fault schedules
  are exactly the interleavings deterministic tests cannot schedule — a
  jqwik stateful sequence over the local-cluster launcher and testkit
  compositions is property-based testing where it counts, on machinery
  jqwik already ships.
- **Every crash owes a regression test.** + the accepted family, - the
  rejection, regression the minimized trace as a seed. An unfixed crash
  with no seed-bank entry is a campaign that didn't finish.
- **Traces over summaries.** Recorded, replayable, minimized traces are
  the artifact; "it crashed about once an hour" is not reproducible
  engineering.
- **Scouts: one `wave.sh` call. Validators: one message, all agents.**
  Scout concurrency comes from the muse wave; validator concurrency from
  launching the whole wave in a single tool-use block.

Provenance: ported from redeye's fuzz-audit skill (which carries the
oracle-first framing, the oracle-or-drop gate, the mutation self-test, and
the bounded-and-reproducible campaign rules from the Redeye audit family;
proven there by the 2026-11-20 run — 174 candidates → 165 targets, with
exposure≠wiring the dominant correction and self-oracle circularity a
named refutation class). Bean adaptations: the tool matrix (Jazzer under
strict dependency verification, jqwik already wired via the conventions
plugin, NDC/cbor-dataset/catch-up-parity differentials, no cargo-fuzz —
no Rust crate), the category re-anchoring to bean's surfaces, the
FUZZ.md/DEFECTS.md table trackers, and the fixture-family constitution.
**Bean calibration pending**: no fuzz campaign has run in this repository;
the first run's counts and corrections should be recorded here when they
exist — never state bean fuzzing numbers that weren't measured.
