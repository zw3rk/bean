---
name: conformance-audit
description: >
  Adversarial differential conformance audit of bean (this repo, the Java Cardano
  full node) against the pinned upstream cardano-node repository family —
  cardano-node, ouroboros-consensus, ouroboros-network, cardano-ledger,
  cardano-base/cardano-crypto, plutus — at the versions the reference SHIPS.
  Bean is a from-scratch reimplementation, so this skill compares observable
  behaviour only (wire bytes, digests, accept/reject sets, error taxonomy,
  costs), never code structure. Supports any reference/candidate pairing,
  incremental re-verification over a persistent per-pair report, fork-risk
  triage of confirmed divergences, and cross-checking another candidate's
  findings (amaru, dingo) against bean. Use whenever the user asks to compare
  bean against upstream or cardano-node, check conformance, parity, alignment,
  behaviour differences, differential or oracle testing, or fork risk of a
  divergence.
---

# Conformance Audit

Surface behavioural differences between a **candidate** (the implementation
under audit — default: this repo, bean) and a **reference** (the authoritative
external source — default: the pinned cardano-node repository family). The
question is never "does bean's code look like the Haskell's?" (it must not)
but "given the same input, does an observer see the same outcome?" — same
bytes on the wire, same hashes, same valid/invalid verdicts, same error
taxonomy.

Invocation forms:

- `/conformance-audit` — reference = pinned cardano-node family, candidate = bean (this repo).
- `/conformance-audit <subsystem>` — same defaults, scoped to one subsystem (see `references/behavior-surface.md`).
- `/conformance-audit reference=<repo-or-path>[@rev] candidate=<repo-or-path>[@rev] [subsystem]` — any pairing: bean against a different oracle, or two external implementations against each other.
- `/conformance-audit cross-check <pair-report> against candidate=<repo>` — take a findings report produced for a *different* candidate (e.g. a cardano-node↔amaru report) and test which of its findings also apply to bean.

**Evidence discipline, in priority order:** reference source at the pinned
version → governing specs (CDDL under `cddl/specs/`, formal ledger specs,
RFC 8949) → differential execution of both sides. Never derive reference
behaviour from the candidate, and treat bean's own conformance assets
(`conformance/CATALOGUE.md`, `conformance/catalogue/`, `conformance/reviews/`)
as a *map* of where to look — they encode pinned-rev citations worth
re-using, but where they disagree with the reference tree in front of you,
that itself is a finding. Vendored `*.hs` files (e.g. under `.cache/`) are
reference material: read them as reference, never count them as bean code.

Uses the same scout/adjudicator work split as an adversarial audit — verify
these agent definitions still map to the right models before launching, and
probe one batch before any provider switching:

| Role | Agent type | Model | Wave |
|---|---|---|---|
| Contract scout (junior) | muse-spark-1.3, headless — [`.skills/muse-scouts`](.skills/muse-scouts/SKILL.md) | Step 2, whole wave via `wave.sh` |
| Adjudicator (senior) | `senior-reviewer` agent (GLM-5.3 @ max) | Step 3, all batches in one message |

The coordinator (you) owns pinning, batching, probes, and final verification —
and personally source-verifies every confirmed divergence on both sides before
anything is written (see Step 5).

## Severity: behavioural asymmetry + fork mechanism

Base rubric: **CRITICAL** = bean accepts/validates what the reference rejects,
or wrong digests over consensus data; **HIGH** = bean rejects reference-valid
input (interop/liveness) or wrong wire-visible bytes; **MEDIUM** = divergent
error taxonomy / latent encodings; **LOW** = unobservable. Accepting invalid
always outranks rejecting valid. (DEFECTS.md severity vocabulary is
`critical|high|medium|low`.)

For divergences on consensus surfaces, additionally triage by fork mechanism —
this is what the severity should encode:

| Mechanism | Meaning |
|---|---|
| State divergence | Bean's ledger state differs from honest peers → every later block it builds is invalid elsewhere; persistent, no self-healing |
| Adopt-invalid at apply | Bean follows a chain/blocks the reference rejects; triggerable by any peer |
| Reject-valid | Bean refuses what the majority accepts; forks/stalls at the trigger point |
| Admit-invalid + forge | Mempool admits a ledger-invalid tx and packs it → network rejects the block; *remotely plantable by any tx submitter* |
| Liveness-only | Hurts bean before anyone else (timeouts, backpressure, diffusion quality) |

## Step 0 — Pin both sides

1. Resolve the **reference as a repo family**: the Haskell node's behaviour
   does not live in one repo — tx handling spans cardano-ledger and
   ouroboros-consensus; mini-protocols and diffusion live in
   ouroboros-network; block/body codecs span all of them; Praos VRF/ocert
   crypto reaches cardano-base (cardano-crypto-class) and plutus for script
   costs. Resolve *every* repo where behaviour under audit lives and pin each
   (`git rev-parse HEAD`, or the version the reference *ships* — below).
   **Resolution order, concretely:**
   1. Local upstream checkouts on this machine — `ls ~/Projects/iohk/` for
      `cardano-node`, `ouroboros-consensus`, `ouroboros-network`,
      `cardano-ledger`, `cardano-base`, `cardano-api`, `plutus`, and the
      Leios repos (`ouroboros-leios`, `ouroboros-consensus-leios`,
      `cardano-ledger-leios`) when the audited surface is Leios. Verify what
      exists; do not assume. Seed state in
      [`references/upstream-pins.md`](references/upstream-pins.md).
   2. The pinned revs recorded in `references/upstream-pins.md` (re-verify —
      on-disk checkouts drift).
   3. Ask the user.
   Nothing found ⇒ stop and ask; **never audit against remembered upstream.**
2. **Shipped-pin vs master**: cardano-node releases lag master, while bean
   follows live mainnet/Preview/Leios behaviour. Check which dependency
   versions the reference *actually ships* (release tag the networks run,
   `flake.lock`/`cabal.project` pins on the release branch), not just what
   master says. Reference behaviour that exists only on unreleased master
   must be labelled **"upcoming upstream"** in findings — comparing against
   it silently overstates bean's divergence. Symmetrically, Leios behaviour
   may live only in the leios repos/branches: pin those explicitly.
3. Resolve the **candidate**: this repo's working tree; record rev. Candidate
   source scope = `git ls-files '*/src/main/java/*.java'` (package prefix
   `com.zw3rk.bean`). **Exclude** vendored `*.hs` reference files (reference
   material — read, never audit as bean code), residue/worktree directories,
   and `lode/` (documentation and runbooks, a map not truth).
4. Record every revision in the audit tag; read reference sources only at
   the pinned revs — a stale checkout of a *dependency* once produced a
   false re-opening of a settled finding.
5. Ops pre-flight before launching any agent fleet: check free disk space (a
   full disk silently truncates agent outputs); if `git fetch` over SSH is
   blocked, fall back to the HTTPS remote. **Do not use the Nix dev shell or
   any dev-shell make target in bean — it currently hangs**; reading the
   Makefile is fine, and probes must run against already-built jars (Step 4).
6. Read bean's maps before batching: `conformance/CATALOGUE.md` (generated
   index; `conformance/catalogue/*.md` is the authoritative prose),
   `conformance/reviews/` (per-area read-backs that record their own pinned
   revs), `cddl/specs/`, `conformance/ndc/` — and the defect trackers as the
   exclusion baseline (Step 5 dedupe rules; DEFECTS.md is ~1 MB / 4.5k lines —
   never read it whole).

## Step 1 — Scope, prior report, delta

For the default pairing start from
[`references/behavior-surface.md`](references/behavior-surface.md) and the
machine-verified source locations in
[`references/upstream-pins.md`](references/upstream-pins.md) (re-verify the
revs — they drift as checkouts move; the on-disk revs are whatever the last
`git rev-parse` said, nothing more). For any other pairing derive the
behaviour surface fresh (subsystems where the two are supposed to agree, with
reference-repo pointers per row) and persist it as a sibling file if the
pairing is durable.

Maintain a **per-pair report** at `conformance/<reference>-vs-<candidate>.md`
(default: `conformance/cardano-node-vs-bean.md`): every pass appends its
findings with NEW / RE-CONFIRMED / FIXED-AND-MATCHES / RETRACTED markers, so
the next pass has a baseline. Note: `conformance/reviews/` already holds
bean's per-*area* catalogue reviews; per-*pair* differential reports are a
new kind and live beside them, not inside them. On an incremental pass, scope
cheaply first: `git -C <repo> log --oneline <last-pass>..HEAD` on both sides
— if bean's delta is docs-only, say so and re-target the fleet at the
reference's delta and prior findings instead of re-reading everything.

## Step 2 — Contract extraction wave (muse headless scouts)

Fill one prompt file per scout (`/tmp/<tag>/scouts/<SCOUT-ID>.md`), run the
wave detached, extract each report, verify the clean-tree guard — exactly
per [`.skills/muse-scouts/SKILL.md`](.skills/muse-scouts/SKILL.md) ("Usage").
`SCOUT_ENGINE=glm-flash` reverts the wave to in-session `worker` agents
(all in one message).


Each scout produces an evidence table, **not** defect claims. Template:

```
READ-ONLY conformance scout. You are comparing a CANDIDATE implementation
(<candidate-path>, rev <rev>; Java, package com.zw3rk.bean) against the
REFERENCE sources (<reference-paths + revs>; the Haskell cardano-node family).
Do NOT modify files, run builds, or enter the Nix dev shell.

For each contract assigned below:
1. Read the REFERENCE source first and write down the exact behaviour with a
   file:line quote. Never infer reference behaviour from the candidate, its
   tests, its vectors, or its catalogue prose.
2. Then read the candidate implementation and write down its behaviour with
   file:line quote — same discipline: its code, not its documentation.
3. Compare observable outcomes only: encoded bytes, digests, accept/reject
   decisions, error names, ordering, costs. Internal structure is irrelevant.
4. If a probe is cheap to reason about byte-for-byte (an encoding, a hash
   preimage, an error mapping), trace a concrete input through BOTH sides and
   show the two outputs.

REPORT FORMAT per contract:
CONTRACT <id>: <name>
REFERENCE: <file>:<line> — behaviour, with short quote
CANDIDATE: <file>:<line> — behaviour, with short quote
VERDICT:  IDENTICAL | DIVERGENT | UNCERTAIN
DIFF:     <for DIVERGENT: the observable difference and a concrete input that
           exposes it; for UNCERTAIN: exactly what is unknown>
```

Bean-specific scout guidance: when a subsystem has vectors under
`conformance/vectors/<domain>/`, the scout reads the *reference* behaviour
independently — a vector that agrees with bean proves nothing about the
reference. Check each vector's `groundTruth.method` (`conformance/VECTORS.md`):
`haskell-golden`/`haskell-run`/`computed-locally` carry reference-extracted
truth; `derived-from-source` (`GROUND_TRUTH_PENDING`) is a claim, not truth.

On incremental passes, add a dedicated **re-verify scout**: it receives the
prior pair-report's finding list and re-checks each against current code on
both sides, returning CONFIRMED-STILL / FIXED-AND-MATCHES / CHANGED /
RETRACT-CANDIDATE (with evidence). Retractions get argued like findings —
"present-but-empty" vs "absent" once flipped a settled verdict.

## Step 3 — Adjudication wave (senior-reviewer validators, all in one message)

Validators receive every DIVERGENT and UNCERTAIN contract and must:

1. Re-read both cited sources themselves — the #1 failure mode is an
   inverted or stale reference citation.
2. Try to REFUTE the divergence using the known refutation classes:
   - **Runtime context**: the handler read in isolation misses how the node
     drives it (a decode used only on already-validated bytes; a check the
     block fetch pipeline performs upstream of the ledger).
   - **Type semantics**: check the actual element types before reasoning
     about arithmetic (Haskell `Word16`/`Word64` saturation vs Java `int`
     overflow; `Data.Fixed` E34 vs `double`).
   - **Container invariants**: the type name may refute the claim
     (`StrictSeq`/`Set` rejection properties, `MemoBytes` preserving original
     bytes).
   - **Shipped-pin drift**: the quoted reference behaviour may be master-only,
     not what the release the networks run ships — or Leios-branch-only.
   - **Misquote**: re-derive the quote from the pinned tree; agents have
     quoted decoders that don't say what was claimed.
3. Verdict per contract: `CONFIRMED-DIVERGENCE` (severity per the rubric +
   fork-mechanism triage), `REFUTED-IDENTICAL`, or `REFERENCE-UNCERTAIN`.
4. Output a `TRACKER-LINE` for each CONFIRMED-DIVERGENCE, as a DEFECTS.md
   table row (see Step 5 for the format and the machine-check).

Where two scouts conflict on the same contract, the coordinator resolves it
directly in source before adjudication — agent disagreement is a signal to
read harder, not to average.

## Step 4 — Differential execution where feasible

Reasoning is the fallback; execution is the proof. Bean has real oracles —
use them before writing scratch probes:

- `make conformance-check` — conformance index freshness, vector parsing,
  generator goldens (plus `make conformance-index` to regenerate; catalogue
  prose under `conformance/catalogue/` is authoritative over generated
  `CATALOGUE.md`/`MANIFEST.json`).
- **CBOR corpus**: the pinned `conformance/cbor-dataset/` corpus (commit id
  in `conformance/cbor-dataset/pin`; fetched to the gitignored `.cache/`) via
  `make cbor-dataset-fetch` (the only network target) and
  `make cbor-dataset-check` — bean's decoders against the corpus; fails on
  any change to the acknowledged divergences. `cbor-dataset-baseline`
  rewrites the acknowledged set and is for triage commits only.
- **NDC**: `conformance/ndc/` (pragma-org/node-diversity-conformance) via
  `make ndc-fetch` (network) then the offline `make ndc-reports` /
  `ndc-cbor` / `ndc-uplc` / `ndc-ledger` / `ndc-validate`; the ledger-rules
  exact-equality ratchet (`conformance/ndc/ledger-rules.ratchet.json`)
  diverges loudly. `ndc-ledger-baseline` rewrites the ratchet (triage only);
  `ndc-turbo` is opt-in and wall-clock bounded; `ndc-preview` builds a local
  site with bean included.
- **Chain-span parity**: `make catch-up-parity` (conventional vs settled
  catch-up on a real span, digests compared; `SNAPSHOT= CHUNKS= GENESIS=
  [NETWORK=]`), `catch-up-parity-settled` (settled ledger checkpoint + pulser
  sidecar, tail deeper than k), `catch-up-parity-variants` (body/KES faults,
  kill-and-resume).
- **Replay harnesses**: the node-app integration-test replay mains
  (`node-app/src/integrationTest/java/com/zw3rk/bean/node/replay/`:
  GenesisToShelleyReplayIT, MainnetByronUtxoReplayIT, MultiEraReplayIT, …).
- **Plutus corpus**: `plutus-uplc/conformance/` (vendored, runs its 999 cases
  in every `make check` via ConformanceTest); `make conformance-upstream`
  drift-checks the vendored copy against live upstream IntersectMBO/plutus
  (network; optional SUBSET/DEST).
- **Scratch probes** (fallback): `jshell --class-path` over the already-built
  jars under `*/build/libs/` — never inside the Nix dev shell (it hangs; run
  probes against jars produced by a prior Gradle build or wait for the shell
  fix), never by editing tests or fixtures.

When a divergence claim is byte-checkable, run both sides on the same input
and diff the observable output. Compare digests, not eyeballs. An execution
disagreement settles any REFERENCE-UNCERTAIN instantly.

## Step 4b — Cross-check mode (triangulation)

Given a findings report from pairing A↔B (e.g. cardano-node↔amaru, produced
by this same skill in another repo), test it against candidate C (bean — or
the local `~/Projects/iohk/amaru` checkout, when bean is the reference side):
dispatch one scout per report section to verify each finding's *reference
premise* and *candidate-C behaviour*. Three outcomes, all valuable: **shared
bug** (file in C's tracker), **already fixed in C** (convergent validation —
record it), and **the report itself is wrong** (retract in the source report;
prior cross-checks found reports misreading upstream on empty-map decode,
bignum tag heads, cost-model counts, and pv-gating). This mode is cheap
(seeded by an existing report) and catches whole defect classes a fresh audit
misses. There is no dingo checkout on this machine — a dingo-based report must
come from the user.

## Step 5 — Land the findings

This is a BUILD-policy activity in bean: a **read-only audit plus a docs
commit**. The only files a pass writes are DEFECTS.md rows, moves into
DEFECTS.done.md, and the per-pair report. Never change code, tests, or
conformance fixtures to make a divergence go away — **tests and conformance
fixtures are data**; the acknowledged-divergence baselines (`cbor-dataset`,
`ndc-ledger` ratchet) move only in their own triage commits, never to silence
a finding.

Landing mechanics, adapted to bean's tracker format:

- **DEFECTS.md is a markdown table** `| Id | Status | Severity | Finding |
  Location |`. Statuses: `confirmed | disputed | refuted | not verified`.
  Landing = append rows; resolved rows move *verbatim* to `DEFECTS.done.md`.
- **Ids**: letter-prefix + number per pass. Single letters are EXHAUSTED —
  each audit tag takes a fresh TWO-LETTER prefix (precedents: `ZD`, `PF`,
  `HC`); check yours is unused before the first write.
- **TRACKER-LINE format** (what an adjudicator emits, what you append):

  ```
  | <PREFIX><n> | confirmed | <severity> | <behaviour> diverges from reference <ref repo> <ref file>:<line> (<exact observable difference>) | `<bean path>:<line>` |
  ```

- **Coordinator anchor machine-check** before writing any row: parse the
  Location column of the new rows, strip backticks, verify each `path:line`
  against the current tree (`test -f`, spot-read the line), and check id
  uniqueness across DEFECTS.md *and* DEFECTS.done.md. Note the tracker holds
  pre-rename `io.iog.cardano.bean` paths alongside current `com.zw3rk.bean`
  ones — a historical row whose path no longer resolves is tracker
  staleness (a finding), not a reason to skip the check on new rows.
- **Per-batch dedupe**: scoped grep digest of DEFECTS.md (grep the candidate
  class/subsystem names and near-synonyms, read only the hits — never the
  whole ~1 MB file), plus the same against `DEFECTS.done.md` and
  `GLM-DEFECTS.md` (a second, differently-formatted dedupe baseline).
- **Two fresh readers per entry**: the scout and the adjudicator are the two;
  the coordinator is the second reader on the decisive region and personally
  re-reads every confirmed divergence's cited lines on both sides. Anything
  without its two readers lands as `not verified` and stays `not verified`
  until it gets them — never promote it by re-labelling.
- **Tracker staleness is a finding**: rows already fixed in code but unticked,
  package-rename path drift (the `io.iog`→`com.zw3rk` rename above), ids
  duplicated across files. Report verified-fixed rows with evidence; tick
  nothing you have not verified in code.
- **Re-read before writing** — stronger here than usual: multiple concurrent
  writer pipelines land on master, so re-read the tracker tail and the
  per-pair report immediately before appending, and expect the tree to have
  moved since the scouts read it.
- **Commit**: author and committer `Moritz Angermann <moritz@zw3rk.com>`,
  signed; no Co-authored-by/Signed-off-by/Generated-with trailers
  (`scripts/check-commit-trailers.sh` refuses them); message
  `docs(defects): record <tag> conformance divergences`. Update the per-pair
  report (`conformance/…`) with this pass's markers in the same commit —
  DEFECTS.md is a git-excluded machine-local file (its rows never ride a
  commit); the tracked per-pair report is what the commit carries and the
  pass's durable record.

## Step 6 — Hardening loop (offer, don't assume)

After findings land, offer to close the loop: design a differential
fuzzer/probe generator targeting each confirmed divergence class, grounded in
bean's existing harness — the vector schema of `conformance/VECTORS.md`
(kinds: hash/encode/decode/roundtrip/arithmetic/predicate/transition/
select/wire), `conformance/generators/`, the cbor-dataset acknowledged
format, the NDC ratchet — rather than a new format. New vectors enter through
the catalogue workflow (edit `conformance/catalogue/`, regenerate with
`make conformance-index`), as data with declared ground truth, subject to the
AGENTS.md test rules for anything checked in.

## Lessons that keep this honest

- **Citations invert.** A claim that a compact payload is big-endian when the
  reference is little-endian; a mux direction-bit "inversion" sourced from
  stale haddock instead of code; a claim that the CBOR container threshold is
  version-gated when only `Set`/`Map`/`VMap` are (Seq is not — CBOR-01).
  Validators open the reference file; they don't trust quotes.
- **Reference detail is where parity dies.** TxId hashes the exact wire bytes
  of the TxBody, not a canonical re-encoding (ADR-25);
  `hashAnnotated`/originalBytes prepends nothing — no tag, no domain
  separator (ADR-24); the Byron address root is
  Blake2b-224(SHA3-256(…)) — a double hash people skip (ADR-17); the
  PlutusV1 language view is CBOR-encoded twice, on purpose. Assume nothing
  about "obvious" constructions; read the line.
- **The candidate's tests can lock in divergence.** Bean's vectors carry
  `groundTruth.method` precisely to mark reference-extracted
  (`haskell-golden`/`haskell-run`) vs self-generated (`derived-from-source`,
  `GROUND_TRUTH_PENDING`) origins — check it before weighting any vector as
  an oracle.
- **"Resolved" parity items are re-check candidates.** Grep for production
  callers of the corrective code — a prior differential session found 12 of
  153 findings were fixes nobody wired up.
- **Accept-what-reference-rejects is the kill shot.** Hunt it hardest in
  validity rules (UTxO/UTxOW, headers, ocert); it is remotely plantable via
  mempool in most designs.
- **Execution beats argument.** Run both sides whenever possible
  (cbor-dataset, NDC, catch-up-parity, replay ITs, jshell over built jars);
  reserve source-only adjudication for what cannot execute.

Provenance: ported from redeye's `conformance-audit` skill (2026-11-21),
which encodes the workflow shape proven across four production differential
passes — cardano-node ↔ amaru (2026-11-13, 2026-11-17) and cardano-node ↔
bean (2026-11-14, 2026-11-17) — plus the Redeye nova audit (2026-11-17).
This port makes bean the first-class candidate. Those passes validate the
*method* only; this file claims no bean run statistics — bean-side evidence
lives in DEFECTS.md, `conformance/reviews/`, and the per-pair reports this
skill maintains.
