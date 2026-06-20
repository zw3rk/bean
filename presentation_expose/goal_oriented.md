# Goal-Oriented Development — the evidence

*Evidence pack for "Zero to One in Two Weeks: Adventures in /goal-Oriented
Development". Every claim below is backed by a file path, commit hash, or line.
Repo: `/Users/angerman/Projects/iohk/cardano-bean`.*

---

## 0. The timeline that makes the title true

- **First commit:** `9135bb9a` — `chore: scaffold nix flake and Apache-2.0
  project foundation`, **2026-06-07 11:32**.
- **Latest at time of writing:** `1eae7e00`, **2026-06-20 14:26**.
- **Span:** 13 days. **1185 commits.** Per-day (`git log --format='%cd'
  --date=short | sort | uniq -c`):

  | Date | Commits |
  |------|---------|
  | 06-07 | 77 |
  | 06-08 | 83 |
  | 06-09 | 54 |
  | 06-10 | 127 |
  | 06-11 | 70 |
  | 06-12 | 102 |
  | 06-13 | 33 |
  | 06-14 | 90 |
  | 06-15 | 118 |
  | 06-16 | 37 |
  | 06-17 | 76 |
  | 06-18 | 47 |
  | 06-19 | 170 |
  | 06-20 | 101 |

  Average ~85 commits/day. Rule 12 ("frequent meaningful commits") was not
  aspirational.

---

## 1. The initial goal and how it decomposed

**The human goal, stated plainly:** *build a high-performance Cardano node in
Java 25 that can talk to the network, follow the chain, validate it, and
eventually produce blocks* (`CLAUDE.md` root, opening paragraph).

The funny part — and the central thesis of `/goal`-oriented development — is what
that one sentence actually expanded into. "Produce a block" silently entails
**re-implementing roughly half of Cardano from byte formats up**:

- a CBOR codec from scratch (`cbor` module; ADR-0002 chose "build our own");
- the Ouroboros mux/SDU framing + every mini-protocol (`network-mux`,
  `network-protocols`);
- a settled+volatile block store (`storage`);
- the Conway ledger: tx/witness decode, UTXO/UTXOW rules, rewards, epoch
  boundary (`ledger-conway`);
- consensus: Praos header validation, leader election, KES/VRF, the
  `NonIntegral` fixed-point substrate (`consensus`);
- a full Plutus UPLC evaluator + CEK machine + cost model + flat codec
  (`plutus-uplc`);
- the node-to-client (N2C) interface so `cardano-cli` can talk to it
  (ADR-0007);
- in-node Mithril snapshot download + verification (ADR-0013/0014);
- and — because two weeks apparently had room — **Byron** (`ledger-byron`) and
  **from-genesis sync** (ADR-0018), neither of which the original CLAUDE.md said
  it would ever do (CLAUDE.md root: *"never implement Byron or other legacy
  eras"*).

The decomposition was made **mechanical and auditable** rather than vibes-based.
Three artifacts carried it:

1. **The 16 Rules** in `CLAUDE.md` — enforceable working agreements with a
   `make verify-rules` gate (see §2).
2. **The milestone ladder M1–M8** — each with an *external, brutal* acceptance
   criterion (see §4). This is where `/goal` worked best.
3. **`lode/` — living documentation** — the artifact trail of goal
   decomposition: research before code, ADRs for decisions, runbooks for
   repeatable acceptance, reports for results (see §3).

---

## 2. How `/goal` was made rigorous — the 16 Rules as mechanical gates

`CLAUDE.md` (root) frames the 16 rules as *"mechanical gates, not aspirations.
`make verify-rules` runs the lot."* This is the discipline that kept a 13-day
sprint from collapsing into a pile of half-finished subgoals.

The gate is real. `Makefile` line 314:

```
verify-rules: license-check commit-check tech-debt-check docs-check native-access-check dep-direction-check
```

Selected gates and what enforces them:

| Rule | Gate | Enforced by (verified) |
|------|------|------------------------|
| 0 — TDD, test-first | red→green→refactor | `make test-watch`; every early commit tagged `(TDD)` — e.g. `f8491a2e cbor: canonical unsigned-integer codec (TDD)`, `5cb84315 crypto: Blake2b… (TDD)` |
| 4/8 — +/- tests before impl | test-pairing | `scripts/check-test-pairing.sh` (Makefile:136) — separate `test`/`propertyTest`/`integrationTest` source sets |
| 7 — 50-commit tech-debt sweep | cadence | `scripts/tech-debt-check.sh` + `.tech-debt-baseline` (Makefile:305) |
| 9 — regression test per bug | `Regression_<issue>_<slug>` | **48 regression test files** on disk (see §6) |
| 11 — multi-agent research, reviewed | `REVIEW.md` | 3 reconciled reviews: `lode/research/consensus/REVIEW.md`, `…/specs/REVIEW.md`, `…/ouroboros-network/REVIEW.md` |
| 13 — no AI/attribution trailers | banned trailers | `scripts/hooks/commit-msg` |
| 14 — Apache-2.0 | header | `make license-check` (Makefile:299) |

ADR-0008 and ADR-0009 added two *architectural* gates that did not exist at the
start: `native-access-check` (`scripts/check-native-access.sh`) fails the build
if `--enable-native-access` leaks outside the allow-list, and
`dep-direction-check` (`scripts/check-dependency-direction.sh`) fails on any
upward or `ledger→native` dependency edge. Goal-orientation here produced its own
guardrails: the goal "keep the module graph honest" became a CI failure, not a
code-review note.

---

## 3. The `lode/` artifact trail — goal decomposition you can read

`lode/` is the project's living documentation (rule 2). It is the paper trail of
every goal that was researched before it was coded. `find lode -type f | wc -l`
shows it is substantial; the structure:

- **`lode/decisions/` — 20 ADRs (0000–0019).** Explicit architectural goals and
  the decision that closed them. Catalogued in §5.
- **`lode/research/` — ~90 files** across `cbor-cddl`, `consensus`, `crypto`,
  `ledger`, `mithril`, `ouroboros-network`, `plutus`, `performance`,
  `reference-nodes`, `specs`, `storage`, `fuzzing`, `genesis-sync`, `wallet`,
  `test-fixtures`, … Each topic gets an `index.md`; the spec-critical ones get a
  `REVIEW.md` (rule 11).
- **`lode/runbooks/` — repeatable acceptance procedures** —
  `preview-spo-production.md`, `m6-soak-crosscheck.md`,
  `phase2-divergence-forensics.md`, `fork-choice-differential.md`,
  `conway-devnet-and-crosscheck.md`. These are how a brutal gate gets re-run.
- **`lode/plan/` — ~24 decomposition plans** —
  `module-boundaries-refactor.md`, `block-producer-readiness.md`,
  `phase-2-enforcement.md`, `sync-from-genesis.md`,
  `conway-governance-pparam-enactment.md`, `dijkstra-hardfork.md`, etc.
- **`lode/reports/`, `lode/review/`, `lode/postmortem/`, `lode/audit-*.md`** —
  the after-action record, incl. four security/network audits
  (`audit-2026-06-10.md`, `-06-12-security.md`, `-06-13-security.md`,
  `-06-19-network.md`) and a `postmortem/2026-06-12-node-restart-overlay-gap.md`.
- **`lode/roadmap.md`** — the phase plan; §9 ("Known gaps gating enforcement /
  mainnet") is the honest current gap list and is itself the best evidence that
  goal-orientation was disciplined about *what was not yet done*.

The discipline cuts both ways: `lode/` even **annotates its own staleness**.
`roadmap.md` opens with *"⚠ STALE — read §9 first… §0–§8 below are a 2026-06-10
snapshot and are now substantially out of date"*. A goal-driven doc that admits it
has drifted is rarer than it should be.

### The multi-agent research pattern (rule 11)

Three `REVIEW.md` files reconcile **two independent research passes** before any
safety-critical code was written:

- `lode/research/consensus/REVIEW.md` — *"Two independent passes over
  IntersectMBO/ouroboros-consensus main … All four CONFIRMED verbatim, no
  refutations."* The four claims gate the chain-selection comparator (a wrong
  tiebreak silently follows minority forks). The review flags the load-bearing
  trap: *"The `Down` inversion is load-bearing and counterintuitive."*
- `lode/research/specs/REVIEW.md` — two passes on the Cardano Blueprint,
  self-verified via `gh api`.
- `lode/research/ouroboros-network/REVIEW.md` — two passes (web + local Haskell
  source) on the mux/handshake/mini-protocols, *"Independently corroborated by
  the Cardano Blueprint."*

---

## 4. Milestones M1–M8 — where "done" meant an *external, brutal* oracle

This is the gold. `/goal` worked best precisely when "done" was not a self-graded
checkbox but **an external system that either accepts your bytes or doesn't**. The
network is a merciless examiner: a forged block is adopted or it is orphaned;
`cardano-cli` decodes your reply or it errors.

| Goal (milestone) | Date / commit | Subtasks | Acceptance signal (the oracle) | Outcome | Evidence |
|---|---|---|---|---|---|
| **M1** Talk & follow | 06-07 → 06-07 | mux, N2N handshake, ChainSync, BlockFetch, KeepAlive | Live **Preview** relay completes handshake; we follow the tip & persist raw blocks | ✅ done | `9d034e4e network-protocols: N2N handshake; live Preview gate (TDD)`; `e9aa92f6 chainsync: follow the Preview tip…; gate 2`; `7db153e9 blockfetch: …gate 3`; ITs `PreviewHandshakeIT`, `PreviewChainSyncIT`, `PreviewBlockFetchIT` |
| **M2** Validating relay | by 06-13 | Conway snapshot load, UTXO/UTXOW, rewards, epoch boundary | Phase-1 validation matches forward; `ab6e8c83 blockfetch: verify header + body hashes against the live relay (M2)` | ✅ done | `ab6e8c83`; ITs `PreviewForwardValidationIT`, `PreviewWitnessIT` |
| **M3.5** SPO interop gate | **06-08** | KES/VRF signing, leader election, body assembly, header validation | **A stock cardano-node adopts our forged blocks byte-for-byte** on a private Conway devnet | ✅ PASSED | `8a3b9694 …Praos header validation — the verify side of the forge (M3.5)`; `1c95469a node: load cardano-node pool keys; forge as the registered pool (M3.5)`; `9f4a5f86 lode: record the M3.5 gate result and three interop fixes`; IT `DevnetForgeAsPoolIT`, `DevnetValidateIT` |
| **M3.5** VRF-on-the-wire | 06-08 | identify the *exact* VRF variant | `96a537c0 crypto: VRF is draft-03 (80B proof), not batch-compat — proven vs a live node (M3.5)` | ✅ proven live | `96a537c0` |
| **M4.2** cli submit | **06-08** | N2C transport + handshake + LocalTxSubmission | **A stock `cardano-cli 10.15.1` submits a Conway tx through our socket and we compute the byte-identical txid** | ✅ done | `176f045e node: M4.5 gate — stock cardano-cli submits a tx through cardano-bean` |
| **M4.5** pool-reg gate | **06-09** | LSQ (tip/utxo/pparams), build-raw flow, N2N diffusion | **A stock cardano-cli registers the BEAN stake pool on Preview through bean's socket**; landed on-chain; oracle-verified vs a node | ✅ PASSED | `aac898ea docs: M4.5 gate PASSED — BEAN pool registered on Preview through bean`; `9e5b0ced …query utxo serves the real synced ledger, oracle-verified` |
| **M5** Plutus phase-2 | 06-12 | UPLC AST, parser, **flat codec**, CEK, 101 builtins, BLS via blst, real cost model | **999/999 UPLC conformance** (value **+** execution budget) vs current upstream `IntersectMBO/plutus`; differential vs canonical `uplc`/PluC | ✅ conformance done; live *enforcement* gated (§7) | `9610e161 …vendor current upstream conformance corpus (999/999)`; `ce2b91cf …real Plutus cost model — 999/999 budget conformance`; `f13660a2 lode: verify all 12 on-chain scripts byte-exact vs uplc@252301c` |
| **M6** Preprod→Mainnet | 06-13 → ongoing | Mithril verify+download, off-heap UTxO, soaks | van-Rossem soak served pparams **byte-identical to the oracle across epoch 293→294**; header-enforce flip gated on the G1 nonce soak (§7) | 🟡 in progress | `25cf43d2 docs: van Rossem soak PASSED — served pparams byte-identical to the oracle across 293→294`; ADR-0013/0014; roadmap §9.1 |
| **M7** Dijkstra HF | 06-17+ | era-agnostic foundation | bean recognises + names Dijkstra (era idx 7 / arm 8) | 🟡 M7.0 done; codecs gated on CDDL freeze | ADR-0012 |
| **M8-net** From-genesis sync | 06-17 → 06-19 | Byron OBFT, genesis UTxO, TPraos VRF, P2P, turbo pipeline | **Verify EVERY block's VRF from genesis over the real Preview chain**; 3.48× full validation in 37.5 min, 0 violations | ✅ works live | `24f45670 …from-genesis TPraos VRF verification — η₀ cracked (M8.2)`; `fe1e4f08 …verify EVERY block's VRF from genesis, whole chain (M8.2)`; `1a6adbb7 docs: record the 3.48x full from-genesis validation (37.5 min, 0 violations)`; ADR-0018 |

> Note the dates. The **M3.5 interop gate — "a real cardano-node adopts our
> blocks" — passed on 2026-06-08, the *second day* of the project.** And the
> **M4.5 gate — a stock cardano-cli registers a pool through our node — passed on
> day 3.** Whatever else `/goal` did, it front-loaded the brutal external checks.

### The three best "external brutal acceptance" examples

1. **M3.5 — "a stock cardano-node adopts our forged blocks byte-for-byte."**
   You cannot fudge this: the reference node either extends its chain with your
   block or it discards it. Evidence: `9f4a5f86`, IT `DevnetForgeAsPoolIT`,
   `DevnetValidateIT.java:43` (*"the KES + VRF + opcert + leadership checks all
   agree with a real node, byte-for-byte"*).

2. **M4.5 — a stock `cardano-cli` registers the BEAN pool on Preview *through
   bean's socket*, and it lands on-chain.** The inverse of M3.5 and arguably
   harder: bean has to *be* the node a third-party tool trusts. Evidence:
   `aac898ea`, `lode/runbooks/preview-spo-production.md`.

3. **M5 — 999/999 UPLC conformance, value *and* execution budget**, against the
   current upstream `IntersectMBO/plutus` corpus, cross-checked against the
   canonical `uplc` evaluator built from the corpus commit. A passing *value* can
   be a coincidence; a byte-exact CPU + memory budget on 999 cases is not.
   Evidence: `9610e161`, `ce2b91cf`, `f13660a2`.

---

## 5. The ADRs — explicit architectural goals, dated and closed

`lode/decisions/index.md` lists all 20. They are the record of *deliberate*
goals (not bugs), each opened and closed with rationale:

- **0001** default branch is `master`
- **0002** build our own CBOR, networking, storage *(the foundational
  "reimplement half of Cardano" decision)*
- **0003** VRF via the IOG libsodium fork through Java FFM
- **0004** bootstrap from a Conway ledger snapshot (skip Byron) *(later partly
  reversed by 0018 — see §7)*
- **0005** Java 25 LTS + Gradle 9, provisioned by nix
- **0006** off-heap storage *(or rescope the claim — an honest ADR)*
- **0007** node-to-client interface (be the node `cardano-cli` talks to)
- **0008** confine native access to a `crypto-ffi-sodium` leaf *(became a CI
  gate)*
- **0009** extract a `consensus` module *(became a CI gate)*
- **0010** UTxO/LedgerDb off-heap store via MemorySegment
- **0011** `bean-index` — tiered, rollback-aware indexer
- **0012** era-agnostic architecture (Dijkstra readiness)
- **0013** genesis sync vs hardening snapshot-bootstrap trust
- **0014** in-node Mithril snapshot download
- **0015** split `LedgerValidator` into UTXO + UTXOW
- **0016** extract the Data-CBOR codec from `Builtins` into `DataCbor`
- **0017** unified N2N diffusion layer (`N2nDuplex`)
- **0018** sync from genesis — full historical validation
- **0019** adopt the Open Knowledge Format (OKF) for `lode/`

ADR-0004 vs ADR-0018 is itself a goal-orientation story: the project explicitly
decided to *skip Byron and bootstrap from a Conway snapshot* (0004), then later
decided the opposite — *full historical validation from genesis* (0018), which
dragged in the entire `ledger-byron` module the original CLAUDE.md swore off.
Goals evolved; the ADRs make the evolution legible.

---

## 6. Regression discipline as a goal (rule 9)

Every bug became a named, dated goal: a failing test before the fix.
`git ls-files '*Regression_*'` returns **48 files**. They read like a field guide
to "what reality does that the spec doesn't say":

- `Regression_preview_114551628_empty_multiasset_value` — a specific Preview
  block at slot 114551628 (see §7 / personality pack).
- `Regression_conway_decode_leniency`,
  `Regression_preprod_noncanonical_integer` — the chain is laxer than the CDDL.
- `Regression_nonce_duplicate_block_double_fold`,
  `Regression_37_past_freeze_nonce_resumption` — the η self-evolution saga.
- `Regression_phase2_*` (10 of them) — the Plutus phase-2 forensics trail.
- `Regression_peersharing_ipv4_octet_order`,
  `Regression_ns8_segwit_header_arm_offset` — byte-order / era-arm gotchas found
  live during M8-net.

The TDD ordering is visible in the log: e.g. `1c56ff72 …failing test — empty
multiasset…` precedes `bb462b99 …decode an empty-multiasset output value as ada`.

---

## 7. Where goal-orientation worked vs. backfired

### Worked — external brutal acceptance

When the acceptance signal was an **external oracle bytes-must-match**,
`/goal` was at its best. The node adopts the block or it doesn't (M3.5). The cli
decodes the reply or it errors (M4.5). 999 conformance budgets match or they
don't (M5). There is no room to declare victory prematurely, so the subgoals
self-corrected. The whole `lode/runbooks/*-crosscheck.md` / `*-differential.md`
family exists to make these oracles **re-runnable**, which is what kept "done"
honest across 1185 commits.

### Needed adult supervision — goals where the oracle was *internal* or *deferred*

1. **The Plutus flat-decode desync that gated M5 enforcement.** UPLC conformance
   hit 999/999 against the *textual* corpus — but the textual corpus uses builtin
   *names*, while real on-chain scripts use *flat tags*. bean had invented its own
   flat-tag numbering that diverged from the canonical `DefaultFun` map from tag
   16 onward (`lode/research/plutus/builtin-flat-tags.md`; regression
   `Regression_builtin_flat_tags`). **The goal "pass conformance" was *met* while
   the real goal "evaluate real scripts" was *not*** — a textbook case of
   optimising the measurable proxy. It took a *second*, harder oracle (the
   `make onchain-diff` differential against the canonical `uplc` on real
   validators) to surface it. Live phase-2 *enforcement* remains monitor-mode-only
   (`roadmap.md` §9.2; `BlockValidator.java:242` *"⚠ block phase-2 divergence"*).

2. **The cross-boundary nonce (η) self-evolution.** Header validation is wired in
   **monitor mode** and "never rejects" (`HeaderMonitor.java:37-40`,
   `FullNodeMain.java:436`). The G3 enforce flip is gated on the **G1 nonce
   soak**: header validation is clean *within* the snapshot epoch but was
   *100%-divergent past the first epoch boundary* until the duplicate-block
   double-fold bug was root-caused
   (`Regression_nonce_duplicate_block_double_fold`, `roadmap.md` §9.1). A goal
   that *looks* done in-epoch and detonates exactly at a boundary is the kind
   that needs a human reading the soak logs.

3. **"Done" milestones that quietly reopened.** CLAUDE.md lists M2/M3/M4 as
   *done*, yet `roadmap.md` §9 is an entire section titled *"Known gaps gating
   enforcement / mainnet"*. The honest framing — validation is wired but in
   **monitor mode**, logging divergences rather than rejecting — is good
   discipline, but it shows that "milestone done" and "feature enforced in
   production" were two different goals that `/goal` sometimes let blur.

### The funny contrast

The human goal was four words: *"produce a Cardano block."* The actual subgoal
tree, by commit evidence, was: reimplement CBOR (`6478a919`), the mux
(`96784eeb`), every mini-protocol, the Conway ledger (`38c8faff`), KES + VRF +
opcert (`4160ae9b`, `96a537c0`), the Praos leader maths in a hand-built
fixed-point substrate (`NonIntegral.java` — *"a faithful port… it must match the
reference's algorithm and rounding exactly"*), a whole Plutus evaluator
(`plutus-uplc/Builtins.java`, 2884 lines), **and then Byron and from-genesis
sync that the project had explicitly promised never to build**
(`CLAUDE.md`: *"never implement Byron"* vs `ledger-byron/` + ADR-0018). The clean
version: `/goal` is excellent at "decompose until each leaf has an external
oracle" — and the leaves of "produce a block" turn out to be most of Cardano.

---

## 8. One-line summary for the slide

> Thirteen days, 1185 commits, 20 ADRs, ~90 research docs, 48 regression tests,
> and the second-day acceptance criterion was *"a real cardano-node adopts our
> block byte-for-byte."* `/goal` works when the examiner is the network.
