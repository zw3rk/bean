# cardano-bean — Presentation Exposé (merged)

_Zero to One in Two Weeks: Adventures in /goal-Oriented Development._

Merged single-file edition. Companion data files (not inlined): `milestones.json`, `timeline.csv`, and `raw/`.

---


<!-- ===== SOURCE FILE: presentation_expose.md ===== -->

# Presentation Exposé: Zero to One in Two Weeks
### *Adventures in `/goal`-Oriented Development* — a factual grounding pack

> **What this is.** An evidence pack for the talk about building **cardano-bean** — a Cardano
> node in Java 25 — with Claude Code and `/goal`-driven development, culminating in a block on
> the Cardano **Preview** network. Every major claim is pinned to a commit hash, file:line,
> koios query, or generated raw file. This top-level report synthesises; the per-topic files
> (`timeline_narrative.md`, `architecture.md`, `code_excerpts.md`, `goal_oriented.md`,
> `funny_failures.md`, `metrics.md`, `tests.md`, `personality.md`, `first_block_evidence.md`)
> carry the depth. Nothing here was committed; no source files were modified.
>
> **Redaction:** only public material appears (commit hashes, file paths, on-chain tx/block
> hashes, pool IDs, public addresses). No private keys, mnemonics, or secrets — verified by the
> agents that read the key directories.

---

## 1. Executive Summary

```
Project name:                cardano-bean (a Cardano node in Java)
Repository path:             /Users/angerman/Projects/iohk/cardano-bean
Primary language:            Java 25 LTS (Temurin JDK 25.0.3)
Build tool:                  Gradle 9.4.1 (Kotlin DSL), inside a nix dev shell; Makefile is the entrypoint
First commit:                2026-06-07 11:32:31 +0900   (9135bb9a "scaffold nix flake")
Latest inspected commit:     2026-06-20 14:26:21 +0900   (1eae7e00 bean-index oracle cross-check)
Day numbering used in this pack:   Day 1 = 2026-06-07 (first commit). There is no "Day 0".
Elapsed to first ADOPTED block:    11 days (2026-06-07 → 2026-06-18 = Day 12)
Active development days:      14 (a commit every active day, 2026-06-07 → 06-20 = Day 1–14)
Total commits:               1,185 on master · 2,537 across all branches
Total Java files:            909
Approx Java LOC:             147,302
Test methods:                1,967 (1,945 @Test + 22 jqwik @Property) · 362 test files · 44 regression tests
Gradle modules:              19
Preview network block produced?   YES — adopted onto the canonical chain (koios-confirmed)
First adopted block timestamp:    2026-06-18 03:05:30 UTC
First adopted block slot:         115,095,930  (epoch 1332)
First adopted block hash:         8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918
First adopted block number:       4,393,074
Issuer pool:                      BEAN2 (pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g)
Evidence for first block:         koios /pool_blocks (preview.koios.rest) — see §4 + first_block_evidence.md
```

### Presentation framing

> In plain English, this project went from **an empty Java repo (Day 1, 2026-06-07) to a block
> on the canonical Cardano Preview chain (Day 12, 2026-06-18) — about eleven days.** That block,
> koios-verified, is the only "One" in the title; everything before it is internal progress, not
> a block the public network kept.
>
> The most presentation-worthy technical arc is **"forging was the easy part; being heard was
> the hard part."** The forge *pipeline* — VRF leadership, KES signing, the era-wrapped block —
> came together fast (much of it on the first day, with real library-backed crypto, not stubs),
> and a stock cardano-node adopted bean's block byte-for-byte on a **devnet by Day 2**. But the
> first block the *public network* actually kept didn't land until **Day 12**, gated not by
> cryptography but by **stake activation and block diffusion** — the first real Preview forge
> (Day 10) was *orphaned* because the node served the block to nobody. (Note: the first-day forge
> was not yet node-adoptable — that needed the Day-2 fix `a9b09ff7` — and its VRF was even bound
> to the wrong draft variant; treat "fast" as "the pipeline came together," not "a chain-valid,
> network-accepted block existed in hours.")
>
> The funniest recurring failure mode was **bugs that were invisible to the tests that passed
> and only showed up against brutal external reality** — the orphaned block, the epoch-nonce
> double-fold, a de Bruijn off-by-one, and an invented builtin-tag numbering that all sailed
> through green suites and were caught only by the live network, a real on-chain script, or a
> stock-node oracle.
>
> The most impressive code path is **the forge loop** (`consensus`: `ForgeLoop` / `BlockForge` /
> `LeaderElection`) — VRF leadership → KES-signed 10-field header_body → era-wrapped block —
> byte-identical to what a Haskell node produces.
>
> The most suspicious-looking but effective hack is the **empty-multiasset decode leniency**
> (decode `[coin, {}]` as ada because the chain really does that) and its sibling, the
> **one-line nonce-double-fold idempotency guard** that fixed 82% header divergence past a live
> epoch boundary.

---

## 2. Repo Facts

| Fact | Value | Source |
|---|---|---|
| Language / runtime | Java 25 LTS, virtual threads, Foreign Function & Memory API | `CLAUDE.md`; `raw/toplevel_ls.txt` |
| Build | Gradle 9.4.1 Kotlin DSL, nix dev shell, self-documenting Makefile | `raw/gradle_modules.txt`; `CLAUDE.md` |
| Modules (19) | cbor · crypto · crypto-ffi-sodium · network-mux · network-protocols · storage · ledger-conway · ledger-byron · ledger-api · consensus · plutus-uplc · node-app · bean-wallet · bean-index · tx-fuzzer · testkit · benchmark · buildSrc · (root) | `raw/gradle_modules.txt` |
| Commits | 1,185 master / 2,537 all branches | `raw/commit_count*.txt` |
| Java | 909 files, 147,302 lines | `raw/java_file_count.txt`, `raw/java_loc_total.txt` |
| Tests | 1,967 methods, 362 files, 44 regression | `tests.md` |
| Discipline | only 5 TODO/FIXME/HACK grep hits in 147k lines (≈2 genuine) | `raw/todos_hacks.txt` |
| Crypto policy | **zero hand-rolled primitives** (rule 10): BouncyCastle, libsodium-vrf, blst, ed25519-dalek | `CLAUDE.md` §Crypto policy |
| Governance | "16 Rules" wired as a mechanical `make verify-rules` gate | `CLAUDE.md`; `tests.md` |

### Enforcement posture (monitor vs enforce) — the honest status

A slide must not call bean a "fully validating/enforcing node" without this caveat. bean
*follows the network's already-validated chain, applies every transaction to its own
UTxO/state, and independently re-validates* — but **what it does on a disagreement
depends on the layer and the path.** Verified against the code (not the roadmap, which is
stale on this), 2026-06-20:

| Layer | Single-peer follow | Multi-peer follow (`--ledger-peers`) | Mempool | Reality |
|---|---|---|---|---|
| **Header** (Praos: opcert/KES/VRF, leader σ) | **monitor-only** — logs, never rejects the block (`HeaderMonitor` "never throws and never rejects"); only stops the *producer* forging on a bad tip | **enforced** — `PeerHeaderValidator` excludes invalid headers from fork choice (selects only validated chains) | n/a | crypto+nonce **fixed & confirmed live** (G1, 5 Preview boundaries, 0 divergences); single-peer *reject* path is the remaining wiring |
| **Phase-1** (UTXO/UTXOW, conservation, fees, sizes, certs) | monitor by default; **enforce** via `BEAN_ENFORCE_VALIDATION` / `--enforce-validation` | enforce flag plumbed | **enforced (always)** | enforce-flip **validated live on testnet** (Preprod + Preview to tip, 0 real rejects); a few state-dependent carve-outs remain (e.g. `ProposalDepositIncorrect`, pool-reg conservation) |
| **Phase-2** (Plutus scripts + budget) | **always monitor-only — trusts the block's `is_valid` flag** | same | **enforced (mempool, since `2decd55c`)** | eval now matches the node on soaked ranges, but the block path does **not** recompute validity — the genuine frontier |

**One-line honest version for a slide:** *"bean re-validates everything; on the
production multi-peer path it already enforces headers and (with the flag) phase-1, both
testnet-soaked to zero false-rejects — but it still trusts the chain's Plutus `is_valid`
verdict, and nothing is flipped on mainnet yet."* The path to closing this is
`lode/plan/honest-enforcing-node.md`.

---

## 3. Timeline (full detail → `timeline_narrative.md`, `timeline.csv`)

**The headline:** the *forge pipeline* came together remarkably fast on the **first day (Day 1,
2026-06-07).** Empty repo at 11:32; first CBOR codec at 11:33; first N2N handshake at **12:05
(33 minutes in)**; the `BlockForge` assembly commit (`48eb70e6`) at 23:06 — **77 commits between
11:32 and 23:55**, with real library-backed crypto (a libsodium VRF binding `c41b5467` at 22:26,
KES). *Caveat (don't oversell this):* the Day-1 block was **not yet node-adoptable** (that needed
`a9b09ff7` on Day 2) and its VRF was bound to the **wrong draft variant**, so this is "the
pipeline existed," not "a chain-valid, network-accepted block existed in hours." The only
externally-verified block is Day 12 (§4).

Per-day commits (master, Day 1–14): `77 · 83 · 54 · 158 · 46 · 109 · 19 · 98 · 110 · 37 · 76 · 50 · 194 · 74`
(peak = 194 on Day 13 / 06-19, the day after the first block landed).

*Day numbering: Day 1 = 2026-06-07 (first commit); Day 12 = 2026-06-18 (first adopted block).*

| Milestone | Date (Day) | Commit(s) | Acceptance signal |
|---|---|---|---|
| Scaffold (empty repo) | 06-07 (D1) | `9135bb9a` | nix flake + Apache-2.0 |
| **M1** talk & follow | 06-07 (D1) | `9d034e4e` handshake, `e9aa92f6` | live Preview handshake v14 |
| **M2** validating relay | 06-07 (D1) | `411d0fa8`, `36c7229e` | phase-1 UTXO/UTXOW from snapshot |
| **M3** forge pipeline assembled | 06-07 (D1) | `48eb70e6` (23:06) | `BlockForge` assembles a block (not yet node-adoptable) |
| **M3.5 gate** | 06-08 (D2) | `9f4a5f86` (+ load-bearing fix `a9b09ff7`) | **stock cardano-node adopts our block byte-for-byte (devnet)** |
| **M4 / M4.2** N2C | 06-08 (D2) | `88efb894`, `176f045e` | `cardano-cli` submits a tx *through bean's socket* |
| **M4.5 gate** | 06-09 (D3) | `aac898ea` | **BEAN pool registered on Preview through bean** |
| **M5** 100% UPLC | 06-12 (D6) | `72423490`, `ce2b91cf` | **999/999 conformance, value + budget** |
| M5 phase-2 integration | 06-14 (D8) | `25e1ef5d` | real-script differential vs canonical `uplc` |
| **M6** Mithril verify/download | 06-15/16 (D9/10) | `602498d2`, `c27ccf24` | in-node bootstrap, fail-closed |
| **M7.0** era-agnostic (Dijkstra) | 06-11 (D5) | `d0b498ae` | recognises/ names era idx 7 |
| **M8** sync-from-genesis | 06-17→19 (D11–13) | `f664d5e5`, `1a6adbb7` | validating replay (Byron walked back for this) |
| **First ADOPTED Preview block** | **06-18 (D12)** | (ADR-0017 build) | **koios attributes block 4,393,074 to BEAN2** |

**"First X" moments** (date · hash): first CBOR codec `f8491a2e` (06-07); first handshake
`9d034e4e` (06-07, 33 min in); `BlockForge` assembly `48eb70e6` (06-07 23:06, not yet
node-adoptable); first stock-node byte-for-byte adoption on devnet `9f4a5f86` (06-08); first
`cardano-cli` submit through bean `176f045e` (06-08); first 100% Plutus conformance `72423490`
(06-12); **first block the public network adopted — 06-18 (koios, BEAN2).** Honest churn is visible too: a
hand-rolled BLS12-381 deleted as a rule-10 violation (`f699dae3`, +634/−760), a self-audit that
caught the live path skipping header validation despite "done" (`3d069bf9`→`d8185377`), an
off-heap A/B recorded as a *net loss* (`7cce95cd`), and "never implement Byron" walked back for
genesis sync (`0362e13e`).

*Caveat: there are no git tags; milestones are inferred from `Mn`/gate markers in commit
subjects. Master commits are integration points — some original work predates them on feature
branches/worktrees (hence 1,185 on master vs 2,537 across all branches). Timestamps are +09:00.*

---

## 4. First Preview Block Evidence (full file → `first_block_evidence.md`)

**The network's first adopted bean block: pool BEAN2, height `4,393,074`, slot `115,095,930`,
hash `8bb143b0…5918`, 2026-06-18 03:05:30 UTC (epoch 1332).** Confidence **HIGH** — koios
`/pool_blocks` returns only canonical-chain blocks and ties this hash to BEAN2's pool id.

The honest arc (keep the plot twist — it's the talk's thesis in miniature):

1. **Forge proven network-agnostic first (M3.5, 06-08):** a stock cardano-node adopts bean's
   forged block byte-for-byte on a devnet. The KES/VRF/opcert/header machinery is byte-exact.
2. **Pool registered on Preview (06-09):** `cardano-cli` registers the BEAN pool *through bean's
   own N2C socket* (M4.5). koios `pool_updates` tx `3f22591b…` (2026-06-09 02:13 UTC). Then a
   ~2-epoch stake-activation wait (σ = 0 never leads).
3. **First forge ORPHANED (06-16):** bean forged a *valid* block at slot 114,954,827 — but
   `FullNodeMain` ran **no responder protocols**, so it served the block to nobody. N2N
   propagation is pull-based; koios never saw the hash. *"A node that could forge a block the
   network would accept — and then didn't tell anyone."* (`ADR-0017`; `n2n-multipeer-diffusion.md`)
4. **Diffusion fixed (ADR-0017, 06-17):** the duplex `N2nDuplex` bundle serves our chain back
   over the connection bean dialed — diffusion behind NAT.
5. **First ADOPTED block (06-18):** BEAN2's block 4,393,074 lands on the canonical chain.

**Production record (koios sweep, all 20 pools):** **12 adopted blocks, 7 producing pools (all
BEAN)**; BEAN4/5/6 and all 10 JAVA pools have landed none (stake not active). Raw:
`raw/koios_first_adopted_block_sweep.txt`. Verify:
`curl -s 'https://preview.koios.rest/api/v1/pool_blocks?_pool_bech32=pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g&order=abs_slot.asc'`

---

## 5. Architecture (full file → `architecture.md`)

Dependencies flow downward only; the production composition root is **`node-app/FullNodeMain`**.

| Module | Role on the path to a block |
|---|---|
| `cbor` | wire + hash bytes; CBOR-in-CBOR tag-24 **byte preservation** (hash the original bytes) |
| `crypto` | Blake2b, Ed25519, **Sum6KES** (signs the header_body), OperationalCert — pure JVM |
| `crypto-ffi-sodium` | **SodiumVrf** (leadership cert) via libsodium-vrf; blst BLS12-381 — the sole native leaf |
| `network-mux` | 8-byte big-endian SDU framing; per-protocol demux on **virtual threads** |
| `network-protocols` | Handshake / ChainSync / BlockFetch / TxSubmission2 / KeepAlive + all N2C |
| `storage` | `ChainDb.addBlock` (tip-linked append), `ImmutableDb`, off-heap `RawUtxoStore` |
| `ledger-conway` | σ/η seeds, mempool body rules, `PraosNonces`, snapshot loader, decode leniency |
| `consensus` | **`BlockForge` / `ForgeLoop` / `LeaderElection`** — the forge itself |
| `plutus-uplc` | CEK / phase-2 (off the first-block path); 1-based de Bruijn |
| `node-app` | wires snapshot + follow + mempool + producer + diffusion + N2C together |

Off the block path: `ledger-byron` (genesis replay only), `ledger-api` (a DIP seam),
`bean-wallet`, `bean-index`, `tx-fuzzer`, `testkit`, `benchmark`.

---

## 6. How a Block Gets Born (full walk → `architecture.md` §"How a block gets born")

The ordered path from per-slot tick to diffusion (file:line in `architecture.md`):

```
ProducerService per-slot tick
  → pick η for the epoch (BlockProducer.produce; live-follow or self-maintained nonce)
  → look up σ (memoized sigmaForEpoch)
  → VRF eval (BlockForge.evaluateVrf → SodiumVrf.prove)
  → leadership test (LeaderElection.isLeader — σ≤0 checked BEFORE f≥1)
  → KES window + evolve (ForgeLoop.evolveTo)
  → chain position from chainDb.tip()
  → body + bodyHash (BlockForge.body)
  → encode 10-field header_body (BlockForge.headerBody)
  → KES-sign + assemble header (Sum6Kes.sign)   ← KES signs serialize'(pvMajor, header_body)
  → hash the FULL header (Blake2b.hash256)
  → era-wrap: header [6, #6.24(hdr)] / block [7, conway]
  → ChainDb.addBlock (tip-linked, synchronized)
  → fold η forward (PraosNonces.applyBlock)
  → drain mempool + DIFFUSE to peers (the step that was missing on 06-16)
```

The eight slide-ready excerpts (with file:line and the commit that introduced each) are in
**`code_excerpts.md`**: the forge loop; the 8-byte mux SDU header; the N2N handshake; tag-24
byte preservation; Praos leader election (the σ≤0/f≥1 ordering); KES signing the header_body;
and the two "should not have worked but did" excerpts — the nonce double-fold guard
(`HeaderMonitor`, `d2ddc509`) and the 1-based de Bruijn fix (`CekMachine`, `72423490`).

---

## 7. /goal-Oriented Development (full file → `goal_oriented.md`)

The human goal was four words — *"build a Cardano node that produces a block"* — which silently
decomposed into reimplementing roughly **half of Cardano from the bytes up**: CBOR, mux, every
mini-protocol, the Conway ledger, Praos/KES/VRF consensus, a full Plutus evaluator, the N2C
interface, in-node Mithril bootstrap — and, despite CLAUDE.md swearing "never implement Byron,"
Byron + from-genesis sync (M8).

What made `/goal` *rigorous* rather than aspirational:
- **16 Rules wired as a mechanical gate** (`make verify-rules`): TDD test-first, positive+negative
  tests before implementation, Apache headers, no AI trailers, native-access confinement,
  downward-only deps.
- **A milestone ladder (M1–M8) where every "done" meant an external, brutal oracle**, not a
  passing self-test. The three best:
  1. **M3.5** — a *stock cardano-node* adopts our forged blocks byte-for-byte on a devnet (Day 2; `9f4a5f86`).
  2. **M4.5** — a *stock cardano-cli* registers a pool on Preview through bean's socket (Day 3; `aac898ea`).
  3. **M5** — **999/999 UPLC conformance**, value *and* execution budget, vs upstream + canonical `uplc`.
- **A `lode/` living-docs trail**: ~20 ADRs, ~90 research notes, reconciled two-pass `REVIEW.md`
  files, 44 regression tests — the artifact record of decomposition.

**Where it backfired (the honest slide):** "pass conformance" was satisfied while "evaluate real
on-chain scripts" was *not* — bean's invented builtin flat-tag numbering diverged from the
canonical `DefaultFun` map from tag 16, so real scripts decoded the wrong builtin; the textual
corpus (names, not tags) couldn't see it. A *second, harder* oracle caught it. Lesson: a goal is
only as good as the oracle that defines "done."

---

## 8. Bugs, Bloopers, and Reality Checks (full reel → `funny_failures.md`)

**Theme:** *green tests prove you match your own assumptions; only reality proves you match the
world.* Every headline bug here passed a green suite and was caught by the live network, a real
on-chain script, or a stock-node oracle.

| Bug | Why it's a slide | Fix / evidence |
|---|---|---|
| **The orphaned first block** | forged a valid block, served it to nobody | ADR-0017 duplex diffusion |
| **Nonce double-fold** | 82% header divergence past a live epoch boundary; the replay diagnostic *structurally couldn't* reproduce it | one-line `lastFoldedSlot` guard, `d2ddc509`, `Regression_nonce_duplicate_block_double_fold` |
| **de Bruijn off-by-one** | commit `56fd2b6b` literally titled "switch to **0-based** de Bruijn" — which was wrong; conformance stayed 100% (corpus uses names) | `72423490`, `Regression_flat_debruijn_one_based_eval` |
| **Invented builtin flat tags** | 999/999 green, yet real scripts ran tag 16 → `sha2_256` instead of `lessThanByteString` | `0ef39e90`, `Regression_builtin_flat_tags` |
| **min-fee off-by-one** | sized tx as `[body,wits,is_valid]` not `[body,wits,aux]`; passed every no-aux test (1 byte == 1 byte), only false-rejected aux txs | `5ea9c935` |
| **"validating relay — done"** | the validators existed but were never wired into the follow loop | security audit 06-12; the sober closer |

---

## 9. Metrics (full file → `metrics.md`)

**Serious:** 14 active days · 1,185 commits (~85/day, peak 194) · 909 Java files / 147,302 LOC ·
1,967 test methods / 44 regression · 19 modules · 999/999 conformance. Biggest modules:
`node-app` 37,269 LOC, `ledger-conway` 33,705. Most-edited file: `FullNodeMain.java` (86 commits).
Cumulative-LOC-by-day curve (numstat proxy) climbs monotonically: 15.5k → 24k → 45k → 53k → 58k →
71k → 72.5k → 91k → 104k → 107k → 115k → 122k → 138k → 153k.

**Absurd but real:**
- **~12,275 lines of Java per adopted block** (147,302 ÷ 12) — or **147,302 lines for the very first one**.
- **~99 commits per adopted block** (1,185 ÷ 12).
- **"block" appears 1,969 times** in the source; the network kept its first one on Day 12 of 14.
- **The crypto they *refused* to write**: rule 10 LOCKED — an earlier hand-rolled BLS12-381 was
  *deleted* in favour of blst.

---

## 10. Tests and Confidence (full file → `tests.md`)

**1,945 `@Test` + 22 jqwik `@Property` = 1,967 methods**, 44 regression tests, across `src/test`
(unit), `src/propertyTest` (jqwik), `src/integrationTest` (live). The full Gradle suite was **not
run here** (needs the nix dev shell + libsodium/blst; expensive) — inventory + documented-green
status only.

The confidence story is **"reality is the oracle":**
1. **UPLC conformance 999/999** — `ConformanceTest` runs the upstream IntersectMBO/plutus corpus
   and asserts *value and execution budget (CPU+mem)* against goldens.
2. **On-chain script differential** — `OnChainScriptDifferentialTest` decodes real on-chain
   validators with bean's own flat decoder and matches the canonical `uplc@252301c` byte-for-byte.
3. **`LedgerStateCrossCheckIT`** — bean's *derived* consensus state reproduces cardano-node's
   *stored* `nesPd`/`nesRu` from a real snapshot, **3879/3879**. Plus M3.5 (`DevnetForgeAsPoolIT`).

`make verify-rules` gates: license headers, no AI/co-author trailers, tech-debt ritual, lode/
doc links, native-access confinement (ADR-0008), downward-only deps (ADR-0009); `make lint`
enforces test-pairing (every production class has a test).

---

## 11. Codebase Personality (full file → `personality.md`)

- **"I have become the spec":** `MaryValueEncoder.java:39` — *"The result is byte-for-byte what
  the node would produce"* (it has internalised Haskell's lexicographic-not-CBOR map ordering).
- **"This is fine":** empty multiasset `[coin,{}]` at Preview slot 114551628 *wedged the
  follower* → commit `bb462b99` literally titled "unwedge follower."
- **Most terrifying abstraction:** `FixedPoint.java` / `NonIntegral.java` — a hand-built 34-digit
  fixed-point matching Haskell's floor-toward-negative-infinity rounding "bit-for-bit," because
  `BigInteger.divide` truncates toward zero.
- **Most optimistic commit:** `24f45670` *"…η₀ cracked"*; runner-up `3a28e072` *"…works live."*
- **Most emotionally-loaded log line:** `BlockValidator.java:242` — `"⚠ block phase-2 divergence
  at slot "` (bean disagreeing with a block the network already accepted — the line that keeps
  phase-2 enforcement in monitor mode).
- **Quotable:** the crypto policy opens *"We **never** implement a cryptographic primitive,"* then
  confesses an earlier hand-rolled BLS12-381 pairing was *"a rule-10 violation that could not
  match IETF hash-to-curve."*

---

## 12. Slide-Ready Claims & Material

Each claim is **safe to put on a slide** with the cited evidence. Confidence noted.

| # | Claim | Evidence | Confidence |
|---|---|---|---|
| 1 | "Empty Java repo → a block on the canonical Cardano Preview chain in **~11 days** (Day 1 → Day 12)." | first commit `9135bb9a` 06-07; koios block 4,393,074 06-18 | **High** |
| 2 | "The forge **pipeline** came together on the **first day** — real library-backed crypto, not stubs (but not yet node-adoptable: that was Day 2)." | `48eb70e6`/`c41b5467` 06-07; fix `a9b09ff7` 06-08 | **Medium** (repo-internal) |
| 3 | "A stock cardano-node adopts our forged blocks **byte-for-byte** on a devnet (Day 2)." | M3.5 `9f4a5f86`; `DevnetForgeAsPoolIT` | **Medium** (repo-internal IT) |
| 4 | "The hard part wasn't cryptography — it was **being heard**. Our first real Preview forge (Day 10) was orphaned because we served it to no one." | ADR-0017; `n2n-multipeer-diffusion.md` | **High** |
| 5 | "**999/999** UPLC conformance — result *and* execution budget." | `ConformanceTest`; `72423490` | **High** |
| 6 | "We wrote a CBOR codec, a mux, every mini-protocol, a Conway ledger, Praos consensus, and a Plutus VM — but **zero cryptographic primitives** (rule 10)." | `CLAUDE.md` crypto policy; deleted BLS `f699dae3` | **High** |
| 7 | "The bugs that mattered were **invisible to passing tests** — caught only by the live network / a real script / a stock-node oracle." | `funny_failures.md` (5 instances) | **High** |
| 8 | "**~12,275 lines of Java per adopted block**; ~99 commits each." | `metrics.md` §7–8 | **High** (arithmetic) |
| 9 | "It re-validates everything and (multi-peer) already **enforces** headers + phase-1, testnet-soaked to **zero false-rejects** — but it still **trusts the chain's Plutus `is_valid`**, and nothing's flipped on mainnet. We know exactly what's left." | §2 enforcement table; `lode/plan/honest-enforcing-node.md` | **High** |

> **Don't overclaim.** Claims 1–8 are the story; **claim 9 is the integrity check** — it's the
> honest answer to "is this a real validating node?" The per-layer posture is in §2; the costed
> path to closing every monitor-mode / trust-the-chain gap is `lode/plan/honest-enforcing-node.md`.
> A node honest about what it does *not* yet enforce is more credible than one that claims to do
> everything — make that a deliberate slide, not a footnote.

**Slide-ready material:**

- **Timeline slide:** the first-day sprint — *"11:32 empty repo · 12:05 handshake · 23:06 the
  forge pipeline"* over the per-day commit bars (peak 194). Speaker note: the M1→M3 *pipeline*
  came together day one — but the block it produced wasn't yet node-adoptable, and the network
  didn't keep one until Day 12.
- **Architecture slide:** the "how a block gets born" pipeline (§6) as a vertical flow; highlight
  the last box (diffuse) in red — *"this box was missing on June 16."*
- **First-block slide:** the koios JSON for block 4,393,074 next to the orphaned-forge slot
  114,954,827. Speaker note: the *pipeline* was day one; the network kept a block on **Day 12** —
  the gap is the whole talk.
- **Code-excerpt slide:** `LeaderElection.isLeader` (σ≤0 before f≥1) — *"the 'VRF puzzle' was
  actually leadership, not the VRF."*
- **Blooper slide:** commit `56fd2b6b` "switch to **0-based** de Bruijn" with a red ✗, beside the
  100%-green conformance bar — *"both true at the same time."*
- **Metrics slide:** "1,969 mentions of 'block' · first one the network kept on Day 12."
- **Honesty / roadmap slide:** the §2 enforcement table (monitor vs enforce, per layer × path) —
  *"it re-validates everything; on the production path it already enforces headers + phase-1, but
  it still trusts the chain's Plutus verdict."* Speaker note: point to `honest-enforcing-node.md`
  as the costed path to fully-enforcing — *being honest about what you don't yet enforce is the
  most credible slide in the deck.*
- **Closing slide:** *"green tests prove you match your assumptions; only reality proves you match
  the world."*

---

## 13. Appendix: Raw Evidence Index

**Generated supporting reports** (this directory):

| File | Contents |
|---|---|
| `presentation_expose.md` | this synthesis |
| `first_block_evidence.md` | the first adopted block + the orphan arc + koios verification |
| `timeline_narrative.md` | day-by-day (14 days) + "first X" table + milestone map |
| `timeline.csv` | 92 milestone rows (date, commit, files/ins/del, milestone, slide angle) |
| `architecture.md` | module table, entry points, mini-protocol inventory, block-birth walk |
| `code_excerpts.md` | 8 slide-ready excerpts with file:line + introducing commit |
| `goal_oriented.md` | the 16 Rules, milestone oracles, where /goal worked vs backfired |
| `funny_failures.md` | 9 failure stories + 6 honourable mentions, all evidence-backed |
| `metrics.md` | serious + absurd metrics, LOC-by-day, module sizes |
| `tests.md` | test inventory, "reality-as-oracle" suites, verify-rules gates |
| `personality.md` | quotable comments, commits, log lines, naming |
| `milestones.json` | machine-readable summary (milestones, excerpts, failures, claims) |

**Raw captures** (`presentation_expose/raw/`):

| File | Contents |
|---|---|
| `head.txt`, `git_status.txt` | HEAD `1eae7e00`; working-tree status |
| `git_log.tsv`, `git_log_all.tsv` | full chronological logs (master / all branches) |
| `git_log_numstat.tsv` | per-commit per-file ins/del (LOC-over-time source) |
| `git_graph.txt`, `branches.txt`, `tags.txt` | branch graph; branches; (no tags exist) |
| `commit_count*.txt`, `commits_per_day.txt` | 1,185 / 2,537; per-day counts |
| `java_files.txt`, `java_file_count.txt`, `java_loc_total.txt`, `java_loc_top30.txt` | 909 files, 147,302 LOC, largest files |
| `test_files.txt`, `test_file_count.txt` | 362 test files |
| `gradle_modules.txt`, `toplevel_ls.txt` | 19 modules; top-level layout |
| `todos_hacks.txt` (+count) | the 5 TODO/HACK survivors |
| `interesting_commits.txt`, `failure_commits.txt` | filtered commit subsets |
| `first_commit_each_day.txt` | one commit per active day |
| `koios_pool_blocks.txt` | BEAN1 canonical blocks |
| `koios_pool_updates.txt` | BEAN1 registration/update certs (on-chain) |
| `koios_first_adopted_block_sweep.txt` | **all 20 pools — the 12-block production record + global first** |

**External oracle:** koios Preview API — `https://preview.koios.rest/api/v1/pool_blocks`,
`/pool_updates`. All chain facts re-verifiable with the `curl` commands in `first_block_evidence.md`.


---


<!-- ===== SOURCE FILE: first_block_evidence.md ===== -->

# First Preview Block — Evidence

> **All data here is public on-chain / public-key material** (pool IDs, tx hashes, block
> hashes, addresses, commit hashes). No private keys, mnemonics, or secrets appear.
> Source of chain truth: **koios** (`https://preview.koios.rest`), the public Cardano
> Preview API. Cross-checked: `unix_time = abs_slot + 1666656000` (1 Preview slot = 1 s),
> verified exact for every block below.

---

## TL;DR — the "we actually did it" moment

**cardano-bean's first block adopted by the Cardano Preview network was forged by pool
`BEAN2` and is block height `4393074`, slot `115095930`, on 2026-06-18 03:05:30 UTC.**

```
Was a block produced on preview?   YES — adopted onto the canonical chain (koios-confirmed)
Network:                            Preview (testnet-magic = 2)
Pool (issuer):                      BEAN2  pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g
Block number (height):             4393074
Absolute slot:                     115095930
Epoch / epoch-slot:                1332 / 11130
Block hash:                        8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918
Block time (UTC):                  2026-06-18 03:05:30 UTC   (unix 1781751930)
Software:                          cardano-bean (Java 25) — a build carrying the ADR-0017
                                   unified N2N diffusion layer (landed 2026-06-17)
Confidence:                        HIGH — koios pool_blocks attributes this canonical-chain
                                   block to BEAN2's pool id
```

There is a **plot twist** the talk should keep (it's the honest, funnier version): bean's
**first *forged* block was orphaned** two days earlier — it forged a valid block the network
*would* have accepted, then never told anyone. See §3.

---

## 1. The headline facts (the first ADOPTED block)

| Field | Value | Evidence |
|---|---|---|
| Produced on Preview? | **yes — on the canonical chain** | koios `pool_blocks` |
| Network | Preview, magic `2` | `lode/runbooks/preview-spo-production.md:108` |
| Issuer pool (bech32) | `pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g` (ticker BEAN2) | `lode/runbooks/preview-pool-registry.md:93` |
| Block number | **4393074** | koios `pool_blocks` |
| Absolute slot | **115095930** | koios `pool_blocks` |
| Epoch / epoch-slot | 1332 / 11130 | koios `pool_blocks` |
| Block hash | `8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918` | koios `pool_blocks` |
| Block time | **2026-06-18 03:05:30 UTC** (unix 1781751930) | koios + slot↔time check |
| Tx count / body size | UNKNOWN (not queried; likely an empty/near-empty block) | — |
| Explorer link | `https://preview.cexplorer.io/block/8bb143b068f96aa12a9afa18eade5fb9ea8403c0db9b76f49d0da740f5235918` (verify; cexplorer indexes Preview) | — |

### Verify it yourself

```bash
# Every canonical-chain block BEAN2 has minted, oldest first:
curl -s 'https://preview.koios.rest/api/v1/pool_blocks?_pool_bech32=pool1sv3j5vd87d5kyrtpqtctf24sdf7s2lm9tu8xpkzrejsqknxrs7g&order=abs_slot.asc' | jq .
# -> first entry: block_height 4393074, abs_slot 115095930, hash 8bb143b0...
```

Raw capture: `presentation_expose/raw/koios_first_adopted_block_sweep.txt`.

---

## 2. The whole production record on Preview (koios, all 20 bean-operated pools)

A koios sweep of every pool the project runs (BEAN1–10 + JAVA0–9) for **canonical** (adopted)
blocks. **12 blocks total, from 7 pools, all in the BEAN family.** The JAVA pools and
BEAN4/5/6 have landed nothing yet (low / not-yet-active stake).

| Pool | # adopted blocks | First adopted block — height / slot / UTC |
|---|---|---|
| **BEAN2** | 2 | **4393074 / 115095930 / 2026-06-18 03:05:30** ← **network's first bean block** |
| BEAN1 | 2 | 4396476 / 115182889 / 2026-06-19 03:14:49 |
| BEAN9 | 2 | 4396589 / 115185640 / 2026-06-19 04:00:40 |
| BEAN8 | 2 | 4396646 / 115187313 / 2026-06-19 04:28:33 |
| BEAN3 | 1 | 4399679 / 115265018 / 2026-06-19 04:43:38 |
| BEAN7 | 1 | 4397027 / 115196665 / 2026-06-19 07:04:25 |
| BEAN10 | 2 | 4398374 / 115230955 / 2026-06-19 16:35:55 |
| BEAN4, BEAN5, BEAN6 | 0 | — |
| JAVA0 … JAVA9 (all 10) | 0 | — |

No pool's history was truncated (max 2 per pool), so **12 is exact**, not a lower bound.
Reading: the first block landed **2026-06-18**, then production opened up the next day
(2026-06-19, epochs 1333–1334) as more pools' stake activated and diffusion was hardened.

Source: koios `pool_blocks` per pool; pool ids from `lode/runbooks/preview-pool-registry.md`.

---

## 3. The arc — registered → forged-but-orphaned → adopted

This is the presentation-worthy narrative, every step pinned to evidence.

### (a) The forge was proven *network-agnostic* first — M3.5 (2026-06-08, day 2)

Before Preview, a **stock cardano-node adopted bean's forged block byte-for-byte** on a
private Conway devnet — the KES (Sum6, 448 B) / VRF (draft-03) / opcert / leader-election /
header_body / block-body machinery is byte-exact.
Evidence: `lode/runbooks/preview-spo-production.md:56-61`; M3.5 gate in `CLAUDE.md`;
integration tests `DevnetForgeAsPoolIT` / `DevnetValidateIT`. Bean was also following Preview
live the same day (handshake v14, tip blockNo 4359719 — `preview-spo-production.md:60-61`).

### (b) BEAN1 pool registered on Preview — through bean's own socket (2026-06-09, day 3)

A stock `cardano-cli 10.15.1` registered the BEAN stake pool on Preview by submitting the
registration tx **through cardano-bean's N2C socket** — bean admitted it, diffused it over
N2N TxSubmission2, and it landed on-chain (the **M4.5 gate**, the inverse of M3.5).

- koios `pool_updates` first registration cert: tx `3f22591b0cf3be752b480d957c26bd087af6655fe04b031b697c37b28e085e13`, block_time **2026-06-09 02:13:19 UTC**, active epoch 1325.
- Evidence: `CLAUDE.md` M4.5; `lode/runbooks/preview-spo-production.md`; raw `presentation_expose/raw/koios_pool_updates.txt`.
- Then a ~2-epoch stake-activation wait (`σ = 0` never leads; `preview-spo-production.md:533-538`).

### (c) The first *forged* block was ORPHANED — it never reached the network (2026-06-16)

bean forged a **valid** block on Preview at **slot 114954827** (2026-06-16 11:53:47 UTC) — but
`FullNodeMain` ran **no responder mini-protocols**, so the block was added to bean's own
`ChainDb` and *never served to any peer*. N2N propagation is **pull-based**; a peer learns our
block only by running *its* ChainSync against *our* ChainSyncServer — which didn't exist on the
connection. **Koios never saw the hash.** The canonical block 4387560 was a different pool's.

> "First diagnosed as a 'lost height battle' — it was worse: the block never reached the
> network at all." — `lode/plan/n2n-multipeer-diffusion.md:46-50`

Evidence: `lode/decisions/0017-unified-n2n-diffusion-layer.md:17-30`;
`lode/plan/n2n-multipeer-diffusion.md:37-59`. (Slot→time via `114954827 + 1666656000`.)

### (d) The diffusion fix — one duplex connection (ADR-0017, 2026-06-17)

The three half-implemented paths (`NodeFollower` = initiators only; `RelayServer` =
responders only; `MultiPeerFollower` = initiators + fork choice, serves nothing) were
converged onto **one duplex bundle, `N2nDuplex`**: after the single handshake, the same
connection runs the full mini-protocol set in *both* directions, so a forged block is served
back to the upstream relay **over the connection bean dialed — diffusion behind NAT, no
inbound listener.**
Evidence: `lode/decisions/0017-unified-n2n-diffusion-layer.md:38-71`.

Follow-on live work (2026-06-17/18) fixed producer-η under multi-peer, inbound handshake junk
handling, a loopback per-IP cap, and a **self-loop** (the governor was sampling bean's *own*
registered relays and bean dialed itself). After these, "real external peers DO pull our
forged blocks" for the first time. `lode/plan/n2n-multipeer-diffusion.md:251-305`.

### (e) The first ADOPTED block — BEAN2, 2026-06-18 03:05:30 UTC

With diffusion wired, **BEAN2's block 4393074 (slot 115095930) landed on the canonical
Preview chain** — the first bean block the network kept. koios attributes it to BEAN2's pool
id. The next day six more BEAN pools followed (§2).

```
before:  bean forges valid blocks → nobody hears them → orphaned (2026-06-16)
fix:     ADR-0017 duplex N2nDuplex — serve our chain back over the dialed connection (06-17)
after:   BEAN2 block 4393074 on the canonical chain, koios-confirmed (2026-06-18 03:05:30 UTC)
why it proves production: koios /pool_blocks returns ONLY canonical-chain blocks and ties
                         this hash to BEAN2's pool id — i.e. the network adopted bean's block.
```

---

## 4. Slide version

> **Slide claim:** "Starting from an empty repo on 2026-06-07 (Day 1), the Java node had a stock
> cardano-node adopting its forged blocks byte-for-byte on a devnet by **Day 2** (M3.5),
> registered a pool on Preview *through its own socket* on **Day 3**, and landed its first block
> on the **canonical Preview chain on Day 12** (BEAN2, block 4393074, 2026-06-18)."

*(Day counting: Day 1 = 2026-06-07, the first commit. There is no Day 0 — consistent with the
rest of this pack. The first-day forge existed but was not yet node-adoptable; the only block the
public network kept is the Day-12 one above.)*

**Evidence:**
1. First commit `9135bb9a` 2026-06-07 11:32 (empty repo, Day 1).
2. M3.5 byte-for-byte adoption on devnet, Day 2 / 2026-06-08 (`CLAUDE.md`; `DevnetForgeAsPoolIT`).
3. Pool registered on Preview via cardano-cli through bean, 2026-06-09 (koios tx `3f22591b…`).
4. First adopted Preview block: koios `pool_blocks` → BEAN2 height 4393074, slot 115095930, hash `8bb143b0…`, 2026-06-18 03:05:30 UTC.

**Confidence: HIGH.** The one honest caveat to keep on the slide: **reach, not correctness, was
the last hurdle** — the *forge* was correct on day 2; getting a block to actually propagate and
win the canonical slot took the diffusion layer (ADR-0017) and adequate stake. Many forged
blocks still orphan on propagation race / low stake (12 adopted to date; `n2n-multipeer-diffusion.md:286-305`).

---

## 5. Open items / honesty notes

- **Exact deployed commit for the BEAN2 forge:** the running node was a `make dist` bundle
  built from a master commit carrying ADR-0017 (2026-06-17) and at/after the producer-η and
  self-loop fixes. The precise bundle hash for the 06-18 03:05 forge is not recorded in-repo
  per-block — bracketed between ADR-0017 (06-17) and the block (06-18). Marked **UNKNOWN** at
  per-block precision; the *capability* commit (ADR-0017 wiring) is dated.
- **Tx count / body size** of block 4393074: not fetched (would need `block_info`/`block_txs`);
  likely empty or near-empty. Marked UNKNOWN.
- **Local log evidence:** the live forge/diffusion logs (`📤 [diffuse] … is pulling our chain`,
  the orphan diagnosis) are described in `lode/plan/n2n-multipeer-diffusion.md`; raw node logs
  live under `node-app/db/preview/` (gitignored, not committed). Not captured here.


---


<!-- ===== SOURCE FILE: timeline_narrative.md ===== -->

# cardano-bean — Day-by-Day Timeline Narrative

A high-performance Cardano node in Java 25, built via `/goal`-driven development with
Claude Code. **Empty repo to a block on the canonical Cardano Preview chain in ~14 active days.**

> **Day numbering:** the first day is **2026-06-07** (the first commit); days are numbered from
> one, so there is no "day zero". The first block the public network adopted landed on
> **2026-06-18** (see that day's section + the milestone map).

- **First commit:** `9135bb9a` — 2026-06-07T11:32 (`chore: scaffold nix flake and Apache-2.0 project foundation`)
- **Latest commit (at extraction):** `74bdb1fc` — 2026-06-20T14:08 (`feat: SMASH (stake-pool metadata) resolution`)
- **Active days:** 14 (2026-06-07 through 2026-06-20, every calendar day)
- **Commits on master:** 1185. **Commits across all branches:** 2537.
- All commits authored by Moritz Angermann (the human-in-the-loop driving the agent).

> **The most striking fact:** the entire M1->M2->M3 *pipeline* — talk to the network, validate
> the ledger, *and assemble a Conway block* — came together on the **first day (2026-06-07)**.
> The `BlockForge` assembly commit (`48eb70e6`) lands ~12 hours after the empty repo — **but
> that block was not yet node-adoptable** (the byte-for-byte adoption fix `a9b09ff7` was the next
> day) and its VRF was bound to the wrong draft variant. So read this as "the pipeline existed in
> hours," **not** "a chain-valid, network-accepted block existed in hours." The only block the
> public network actually kept was much later (2026-06-18, BEAN2 — see the milestone map).

Counts below are from `commits_per_day.txt`. Per-commit diffstats verified via `git show --stat`.

---

## Day 1 — 2026-06-07 (Sunday)
- **Main goal:** Stand up the project and drive straight through M1 (talk & follow), M2 (validating relay), and into M3 (block production) — all in one sitting.
- **Commits:** 77
- **What started working:**
  - CBOR codec, test-first — integers `f8491a2e`, then strings/arrays/maps/tags `6478a919`.
  - **First network handshake** with live Preview `9d034e4e` (~33 min after the first commit).
  - **First chain-sync** — follow the tip, decode a Conway header `e9aa92f6`.
  - **First block parsed** — fetch + decode a real Preview block `7db153e9`. M1 done (`fae7b6e7`).
  - Crypto via libraries (rule 10): Blake2b + Ed25519 from BouncyCastle `5cb84315`.
  - **First Conway tx decoded** `38c8faff`; **first ledger validation** — load snapshot UTxO, validate forward `411d0fa8`; full phase-1 / M2 complete `36c7229e`.
  - Reward calculation verified per-credential vs the node's `nesRu` `8a9f3ff2` (the reward oracle, `892ebc46`).
  - Off-heap settled store `ImmutableDb` `ea9970e0`; a second node syncs *from* bean over TCP `7fe4f0e4` (M2.7).
  - **First KES** (Sum6KES) `f2acfbad`; **first VRF** (libsodium-vrf via FFM) `c41b5467`; **first leader-election math** `8a035003`.
  - **First forged Conway header** (KES + VRF + opcert) `49b71a19`; **`BlockForge` block assembly** `48eb70e6` (a block is assembled — but not yet node-adoptable; the byte-for-byte fix `a9b09ff7` is the next day); forge-and-diffuse SPO cycle `626709aa`; Praos header *validation* `8a3b9694`.
- **What broke / was hard:** VRF proof-size confusion surfaced (corrected next day); zero-stake-pool-never-leads edge `153a650c`. The leadership threshold needed exact fixed-point arithmetic (jqwik laws `48cbf995`).
- **Interesting files touched:** `cbor/`, `network-mux/`, `network-protocols/`, `ledger-conway/`, `crypto/`, `storage/` (`ImmutableDb`, `ChainDb`), the first node main.
- **Presentation-worthy moment:** **Empty repo at 11:32; the forge pipeline assembled by ~23:06 the same day** (`48eb70e6`) — M1, M2, and the M3 forge core in one sitting. (Honest caveat: the block wasn't node-adoptable until the next day's `a9b09ff7`; the network kept its first one on 2026-06-18.)
- **Evidence:** `9135bb9a` `f8491a2e` `9d034e4e` `e9aa92f6` `7db153e9` `411d0fa8` `36c7229e` `c41b5467` `8a035003` `49b71a19` `48eb70e6` `8a3b9694`

## Day 2 — 2026-06-08 (Monday)
- **Main goal:** Prove the forge against a real cardano-node (M3.5 gate); then start the Node-to-Client interface (M4) and reach the M4 submit gate.
- **Commits:** 83
- **What started working:**
  - Reproducible private Conway devnet to referee bean vs a stock node `d4c9a6db`.
  - **VRF wire fact nailed down:** draft-03, 80B proof — proven against a live node, not assumed `96a537c0`.
  - Loads real cardano-node pool keys and forges as that pool `1c95469a`.
  - **M3.5 GATE PASSED** — a stock cardano-node adopts bean's forged block byte-for-byte; three interop fixes recorded `9f4a5f86` (the load-bearing one: full-header hash + `[7, conway_block]` envelope, `a9b09ff7`). Non-empty block adoption proven too `730d1a62`.
  - TxSubmission2 (mux id 4): codec `c914a34b`, state machines `16d76352`, live cross-check `68fe614b`.
  - **M4 starts:** N2C handshake + LocalTxSubmission `88efb894`; Unix-socket submit path `0016d066`.
  - **M4.2 gate:** a stock `cardano-cli` submits a Conway tx through bean's socket `176f045e`.
  - LocalStateQuery `f980fbd0`, LocalTxMonitor `67b50263`; query tip `22867302`; first **full node** (follow + diffuse + serve N2C) `59da3aa8`.
- **What broke / was hard:** A large review-driven hardening pass (CBOR range, mux reassembly buffer, chain-sync deadlock-at-tip, KES key zeroization) `6cdb3c7f` through `9d1850f8` — fixing the day-1 sprint's rough edges.
- **Interesting files touched:** `network-protocols/` (N2C suite, TxSubmission2), node mains (`ForgeServeMain`), devnet scripts.
- **Presentation-worthy moment:** **Two interop gates in one day** — a stock node adopts bean's block (M3.5), *and* a stock cardano-cli submits a tx through bean (M4.2). The node works in both directions.
- **Evidence:** `d4c9a6db` `96a537c0` `9f4a5f86` `a9b09ff7` `68fe614b` `88efb894` `176f045e` `59da3aa8`

## Day 3 — 2026-06-09 (Tuesday)
- **Main goal:** Make N2C serve *real* state from a Mithril snapshot, pass the M4.5 pool-registration gate, and (in parallel) start a GUI wallet and the Plutus module.
- **Commits:** 54
- **What started working:**
  - Serve real 31-field Conway protocol parameters over N2C `23e4a465`.
  - **First Mithril snapshot** recipe (3M Preview UTxOs, no node replay) `f154c693`; serve `query utxo` from it `58a6fec9`; keep it current with followed blocks `bb517f20`.
  - **M4.5 GATE PASSED** — a stock cardano-cli registers the BEAN stake pool *through bean's socket* on Preview `aac898ea` (the inverse of M3.5).
  - **bean-wallet** appears — a 4,400-line JavaFX wallet, Phase 1 `6b03ae6b`.
  - **M5 begins:** UPLC AST + conformance harness `3e327af6`; parser + CEK + builtins `f1ce0da0`; **first conformance pass** 13/17 example tests `e4f46715`.
- **What broke / was hard:** A broad cross-module review/hardening sweep (`95c6bb14`..`8886dbd9`) — null-safety, arity validation, MemPackTxOut truncation. Wallet socket-path and channel-race bugs `8a1810bc`.
- **Interesting files touched:** `node-app/` (SnapshotUtxo, query serving), `bean-wallet/` (new), `plutus-uplc/` (new).
- **Presentation-worthy moment:** **M4.5 gate** — the node self-hosts a real on-chain pool registration; meanwhile two brand-new subsystems (wallet GUI + Plutus evaluator) get scaffolded the same day.
- **Evidence:** `23e4a465` `f154c693` `bb517f20` `aac898ea` `6b03ae6b` `3e327af6` `e4f46715`

## Day 4 — 2026-06-10 (Wednesday)
- **Main goal:** Drive UPLC conformance up, finish phase-2 wiring, do the module-boundary refactors (ADR-0008/0009), and start off-heap UTxO + the M6 soak harness.
- **Commits:** 158 (the busiest day)
- **What started working:**
  - secp256k1 ECDSA + complete ScriptContext, phase-2 finalized `e75552c8`; all V3 bitwise builtins + Schnorr BIP340 `3cf197a4`.
  - Hand-rolled BLS12-381 G1/G2/pairing in pure Java `976f177e`..`b784114e` (later reverted — see Day 6).
  - **Architecture refactors:** extract `crypto-ffi-sodium` native leaf `27c85460`; extract the `consensus` module `8ac517c3`.
  - Off-heap UTxO: `MmappedUtxo` `6745c381`, then `RawUtxoStore` (sorted mmap index over raw bytes) `6ed7d960`, backing validation + queries `f3132ffb`.
  - **`make soak`** — a zero-divergence babysitter comparing bean vs a cardano-node oracle `5705cb12`.
  - Conformance grind: many CEK/parser/de-Bruijn fixes (the failure count walks down: 479 -> 427 -> 390 ...).
- **What broke / was hard:** A long, honest churn of revert/re-apply in conformance and storage — `MmappedUtxo` reverted then restored `01f93229`/`b0c70903`; phase-3 snapshot persistence reverted `aafee276`; builtin arity flip-flops (`6d157c86`/`cdf3264d`/`fb046170`). This is the day the logs read like real debugging.
- **Interesting files touched:** `plutus-uplc/` (CEK, builtins, cost model), `storage/` (off-heap), `crypto/` (BLS), `bean-wallet/` (encrypted vault, coin control).
- **Presentation-worthy moment:** The day of **honest churn** — visible revert/re-apply cycles in the git log; conformance failures dropping in fits and starts. Not a clean fairy tale.
- **Evidence:** `e75552c8` `27c85460` `8ac517c3` `6ed7d960` `5705cb12` `01f93229` `aafee276`

## Day 5 — 2026-06-11 (Thursday)
- **Main goal:** UPLC parser/CEK correctness pass, plan the Dijkstra hard fork (M7), and build out the wallet's UTxO-flow graph.
- **Commits:** 46
- **What started working:**
  - UPLC fixes: integer/sign parsing, BLS validation, string escapes, `MAP_DATA` arity 2->1, CBOR map/list pos-update bug `3f6d297f`..`aa2e7abf`.
  - BIP340 tagged-hash fix + native libsecp256k1 support `78fa69fd` `2294d3f3`.
  - **M7.0 era-agnostic foundation:** Era model `76d54f34`, route block/header decode through the registry `b090d353`; bean recognizes & names Dijkstra at arm 8 `d0b498ae`.
  - Wallet: chain-following history + confirmations `241be735`, Sankey/flow graph modes, persistent history.
- **What broke / was hard:** Graph layout iteration (crossing reduction, waypoint routing, then *dropping* the swoopy routing `7b29ce62`) — a lot of UI polish churn. Post-rebase divergence reconciliation `8cea0639`.
- **Interesting files touched:** `plutus-uplc/`, `network-protocols/` (Era model), `bean-wallet/` (graph views).
- **Presentation-worthy moment:** Planning the **next** hard fork (Dijkstra, era index 7 / arm 8) *before* the node has even hit mainnet — era-agnostic from the foundation.
- **Evidence:** `3f6d297f` `76d54f34` `d0b498ae` `241be735`

## Day 6 — 2026-06-12 (Friday)
- **Main goal:** Reach 100% UPLC conformance honestly (blst pivot), build the Conway governance engine, and differential-test against real on-chain scripts.
- **Commits:** 109
- **What started working:**
  - **The honest BLS pivot:** delete the hand-rolled tower-field BLS, bind supranational/blst via FFM — byte-identical to cardano-base `f699dae3` (634 added / 760 deleted).
  - **100% UPLC conformance** via complete builtins + 1-based de Bruijn `72423490`; swap to the upstream corpus `c5f73634`; **999/999 incl. exact CPU+memory budget** `ce2b91cf`.
  - Real-flat-wire-format codec `dd11d76e` + on-chain differential vs PluC `cbf47a96`; Data-CBOR builtin fixes `d48582bd`.
  - **Conway governance engine** (live pparams via enactment): decode proposals/votes `4ad15003`, GovState, DRep delegation + stake distribution, vote tallies, Ratify/Enact loop `a8fa0d3c`.
  - **van Rossem soak PASSED** — served pparams byte-identical to the oracle across the PV10->PV11 fork `25cf43d2`.
  - Big security-audit remediation wave (CBOR DoS bounds, mux/N2N hardening, **CRY-1** Ed25519 accept-set matches cardano-node via libsodium `40e11d23`).
- **What broke / was hard:** A non-canonical-integer decode that *wedged the follower* — the chain accepts integers bean rejected; loosen decode to match the chain `7ec56fe4`/`60496520`. Empty-multiasset output value wedged block decode `1c56ff72`/`bb462b99`.
- **Interesting files touched:** `crypto/` (blst), `plutus-uplc/` (corpus, cost model, flat codec), `ledger-conway/` (governance), audit fixes across `cbor/`, `network-mux/`, `storage/`.
- **Presentation-worthy moment:** **Two headline wins in one day** — 100% (999/999) UPLC conformance *with budget*, and a clean soak across a live hard fork (van Rossem). Plus the candid blst rewrite (a rule-10 violation, owned and ripped out).
- **Evidence:** `f699dae3` `72423490` `ce2b91cf` `dd11d76e` `4ad15003` `a8fa0d3c` `25cf43d2`

## Day 7 — 2026-06-13 (Saturday)
- **Main goal:** Run a second deep security audit and start wiring the real safety properties (header validation, dup-input rejection, deep-nesting decode).
- **Commits:** 19 (the lightest day)
- **What started working:**
  - **Second deep security audit report** `3d069bf9` — found that the live follow path did no header/block validation despite "M2/M3.5 done."
  - Reject duplicate set inputs at decode (TX-14) `0ec3ede9`; gate ledger apply on chain linkage (N2N-10b) `f2c7c071`; iterative deep-nesting decode so deep native scripts don't blow the stack (CBOR-DEPTH) `6f1af879`.
  - **Praos header validation wired in monitor mode** (CONS-1, increment 1) `d8185377`.
- **What broke / was hard:** The audit itself is the "what was hard" — confronting the gap between docs that said "done" and code that didn't yet validate.
- **Interesting files touched:** `cbor/`, `ledger-conway/`, `node-app/` (HeaderValidator wiring), `lode/audit-2026-06-13-security.md`.
- **Presentation-worthy moment:** **The honesty slide:** a self-audit that says "we wrote a HeaderValidator but never wired it into the live path" — and then fixes it. The talk's "technical, honest" tone made concrete.
- **Evidence:** `3d069bf9` `0ec3ede9` `6f1af879` `d8185377`

## Day 8 — 2026-06-14 (Sunday)
- **Main goal:** Push header validation across epochs, build chain selection + multi-peer follow, finish the TX-7/8/9/10 ledger rules, and integrate M5 phase-2.
- **Commits:** 98
- **What started working:**
  - Evolve the Praos nonce across epoch boundaries in the monitor (CONS-1, inc 2) `33409766`.
  - **Chain selection:** SelectView/ChainOrder Praos fork-choice `6fb551f7`, atomic reorg `505f496d`, ReorgCoordinator `ddcb7b5d`, single-peer fork choice `458785c5`, **MultiPeerFollower** `a036385b`, per-peer header validator `aa0df7ad`.
  - **Perf:** pipeline chain-sync for ~20x faster catch-up `52e68d3f`; batched BlockFetch `768e6f40`; first macro replay baseline `ca3fd0bf`; JMH benchmark module `dea87381`.
  - **M5 phase-2 integration** — ScriptContext encoder + mempool enforcement `25e1ef5d` (5,540 added).
  - Ledger rule completeness: TX-8 pparam limits `354adfb9`, TX-9 native scripts (mint/reward/cert/vote/propose), TX-10 missing+extraneous witnesses, GOV proposal/treasury/DisallowedVoters checks.
  - Live ledger-state tracker (incremental stake, mark/set/go, pots, rewards) cross-checked vs the snapshot oracle `eeb28e97`.
- **What broke / was hard:** A min-fee tx-size parity bug (excludes `is_valid`) caught by a failing regression `4e176cfc`/`5ea9c935`. Praos lab-nonce derivation correction (prev-hash, not own hash) `0c76bfc8`. Collateral ada-only is a *balance* rule, not per-input (Babbage+) `d2d873ec`.
- **Interesting files touched:** `consensus/` (ChainOrder, SelectView), `node-app/` (MultiPeerFollower, trackers), `ledger-conway/` (TX rules, governance, reward calc), `benchmark/` (new).
- **Presentation-worthy moment:** A single Sunday that delivered **multi-peer fork choice**, a **20x catch-up speedup**, and the **M5 phase-2 integration** — the breadth-in-a-day pattern at its peak.
- **Evidence:** `33409766` `458785c5` `a036385b` `52e68d3f` `25e1ef5d` `eeb28e97`

## Day 9 — 2026-06-15 (Monday)
- **Main goal:** Make the Mithril bootstrap trustless (in-node STM verification), close the G1-G8 block-producer-readiness gates, build out P2P peer selection, and hunt phase-2 divergences.
- **Commits:** 110
- **What started working:**
  - **In-node Mithril verification, fail-closed:** ancillary file-hashes `d58e1174`, STM data model + protocol-message hash `e092d84c`, BLS single-sig/lottery `3ce22c05`, AVK Merkle batch path `3f47212b`, **STM aggregate verify** `27fc4efd`, **cert chain to the genesis vkey** `b766216b`/`602498d2`.
  - Block-producer readiness G1-G8: live per-epoch σ in HeaderMonitor/PeerHeaderValidator `5ef471d4`/`a85f1451`, producer maintains live Praos nonces `4964b9dc`, `--producer` wired into the full node `08e5c876`, validate-before-forge (G3) `10100657`, soak gates on bean's own validation divergences `13baacd2`.
  - **P2P peer selection** (governor, stake-weighted ledger-peer sampling, DNS, churn, metrics) across many slices; PeerSharing mini-protocol (id 10) `ef5f4998`.
  - CDDL conformance gate — validate bean's wire encoding vs vendored CDDL `ec16f8f4`; flat-case decode desync fix `52b58083`.
- **What broke / was hard:** **G1 soak finding** — header validation is clean in the snapshot epoch but **100% divergent past the first epoch boundary** `4646cbf6` (self-evolved η wrong; root-caused two days later). A multi-policy mint script-pairing bug `e4bc4db5`. macOS DYLD/SIP breaking `make node` `201c6e29`.
- **Interesting files touched:** `node-app/` (Mithril STM, HeaderMonitor, producer, P2P), `network-protocols/` (PeerSharing, governor), `consensus/`.
- **Presentation-worthy moment:** Bean **verifies the Mithril snapshot certificate chain itself, back to genesis** — it doesn't trust mithril-client; it re-does the BLS aggregate verification.
- **Evidence:** `d58e1174` `27fc4efd` `602498d2` `10100657` `52b58083` `4646cbf6`

## Day 10 — 2026-06-16 (Tuesday)
- **Main goal:** Make bean deployable without nix, bring the Mithril snapshot download in-node, chase phase-2 spend/datum correctness, and fix the reward/σ drift.
- **Commits:** 37
- **What started working:**
  - **`make dist`** — a self-contained unzip-and-run bundle (jars + crypto dylibs + Temurin JDK + launcher), runs on a host with no nix/gradle/JDK `10f52d63`.
  - **In-node Mithril download** (ADR-0014): streaming `.tar.zst` extractor `94f9b857`, aggregator client + orchestrator `c27ccf24`, re-verified fail-closed.
  - V3 SpendingScript datum = inline ⟂ hash (reverting a wrong hash-only fix) `af0a6c22`; `serialiseData` canonical CBOR `d6085df2`; V1/V2 TxId wrapping `be19b38a`.
  - reg_drep cert witness gap fixed (the last phase-1 divergence class) `9bc1186f`; apply enacted ParameterChange pparams to validation+mempool `433280b8`.
  - **module-boundary gates** in `verify-rules` (ADR-0008/0009) `97e4f3fa`.
- **What broke / was hard:** The phase-2 spend datum saga — a 2026-06-15 hash-only fix was *wrong* (Conway uses Babbage spending-datum semantics) and had to be reverted with the correct rule, grounded in the `ctxdump` Haskell oracle `af0a6c22`. Governance pparam staleness HALTED the follower (snapshot pparams go stale) `b91ffb5d`.
- **Interesting files touched:** `node-app/` (Mithril download, governance enactment), `ledger-conway/` (phase-2 datum, reg_drep), `Makefile`/dist scripts.
- **Presentation-worthy moment:** **`make dist`** — "here's a zip; unzip it on a box with nothing installed and it's a Cardano node." The small-footprint promise made tangible.
- **Evidence:** `10f52d63` `c27ccf24` `af0a6c22` `9bc1186f` `433280b8`

## Day 11 — 2026-06-17 (Wednesday)
- **Main goal:** Fix the live-producer G1 nonce bug, then open M8 — full trustless sync from genesis (including Byron + TPraos), plus a JFR-native performance framework.
- **Commits:** 76
- **What started working:**
  - **G1 nonce bug root-caused + fixed:** re-delivered blocks double-folded the VRF into the candidate nonce; an idempotency guard took ~82% divergence to 0 `d2ddc509`.
  - **M8 sync-from-genesis opens** (ADR-0018) `51e22c64`: register Byron..Babbage in the Era model `29b691cb`; **ledger-byron module** + Base58 `0362e13e`; SHA3-256 `9995c0f7`; Byron address decode/encode (CRC32) `5c578692`.
  - ConsensusProtocol era->{OBFT,TPraos,Praos} dispatch `59adb97f`; **TPraos** header decode `f3948f72`, KES+opcert verify `4160ae9b`, overlay schedule `0112afaf`; **from-genesis TPraos VRF — η₀ cracked** `24f45670`.
  - **Full-chain spine verified over 21,616 real Preview blocks** `31e8e4af`; genesis UTxO loader; contiguous **UTxO replay from genesis** `f38e4663`; **M8.10 gate passes** (replay matches the snapshot UTxO) `f664d5e5`.
  - JFR-native live performance/diffusion framework (CDFs, `/metrics`, cross-host cluster diffusion) `99b869a4`..`1a81a378`.
- **What broke / was hard:** The G1 bug needed a *live producer* to reproduce — seeded/in-order validation never triggered the double-fold `d2ddc509`. CLAUDE.md said "never implement Byron"; M8 required walking that back for genesis sync.
- **Interesting files touched:** `consensus/` (TPraos, ConsensusProtocol, GenesisVrf), `ledger-byron/` (new), `node-app/` (UtxoReplay, ChainIntegrity), `benchmark/perf/`.
- **Presentation-worthy moment:** Two beats: the **one-line idempotency guard** that fixed 82% header divergence (`d2ddc509`), and **walking back "we'll never do Byron"** because full genesis sync demanded it.
- **Evidence:** `d2ddc509` `51e22c64` `0362e13e` `24f45670` `31e8e4af` `f664d5e5`

## Day 12 — 2026-06-18 (Thursday)
- **Main goal:** Verify every block's VRF from genesis, complete Byron OBFT + tx/UTxO validation, build a unified multi-era validating replay, and fix the σ-drift root cause.
- **Commits:** 50
- **What started working:**
  - **GenesisVrfReplay — verify EVERY block's VRF from genesis, whole chain** (not a sample) `fe1e4f08`; handles Byron-prefix networks `7badc51e`; Shelley/Allegra/Mary VRF verified on preprod `29367168`.
  - **Byron OBFT complete:** block-signature verification + heavyweight delegation cert + genesis-delegate membership + slot leader `05da9462`; ByronTx decoder, AVVM genesis UTxO, Byron UTXOW witness validation.
  - Unified **multi-era validating replay engine** `e34fb889`; from-genesis validating replay across the **Byron->Shelley boundary** `9b175016`; runnable `make genesis-replay` `05784821`.
  - **σ-drift root cause fixed** — seed VRF keys for ALL registered pools `d0658f1a` (the reviewer's "shouldn't be drifting").
- **What broke / was hard:** σ-drift took a multi-commit investigation (live instrumentation `10a41540`, multi-peer reorg ordering `f310130d`, then the VRF-key-seeding fix). Multi-era tx-body decode needed era-aware leniency.
- **Interesting files touched:** `consensus/` (GenesisVrfReplay), `ledger-byron/` (OBFT, tx, UTXOW), `node-app/` (MultiEraReplay), `ledger-conway/` (multi-era conservation).
- **Presentation-worthy moment:** **Every block's VRF, from genesis, across every era boundary** — bean re-proves the whole chain's leadership lottery, not a spot check.
- **Evidence:** `fe1e4f08` `05da9462` `e34fb889` `9b175016` `d0658f1a`

## Day 13 — 2026-06-19 (Friday)
- **Main goal:** Trustless from-genesis N2N sync that's *fast*; a sweeping principles/architecture cleanup; a tx fuzzer + N2C/N2N hardening; UPLC DoS hardening; and a no-nix Raspberry-Pi bundle.
- **Commits:** 194 (the single busiest day)
- **What started working:**
  - **Trustless from-genesis N2N sync orchestrator — works live** `3a28e072`; throughput 62 -> 327 blk/s via overlap pipeline + batch fsync `796b8607`; parallel multi-connection BlockFetch `5a33bd02`; PeerSharing discovery `fedd71cf`.
  - **ed25519-dalek batch witness verify** (via FFM) for settled history `4c7b4499`; pluggable libsodium Blake2b `4e227d91`; **3.48x full from-genesis validation: 37.5 min, 0 violations** `1a6adbb7`.
  - **tx-fuzzer module:** adversarial Conway tx generator + oracle `21bf3fbf`, jqwik no-crash properties + deep-nesting/length-bomb hardening `79afbe25`, real-on-chain seed corpus `516f6703`, N2N malicious-peer fuzzing `ea76a216`. Hash-length enforcement sweep (txid/cert/multiasset/datum) `696739a9`+.
  - **UPLC DoS hardening** (U-1..U-8): bound flat-decoder recursion `dc57367b`, reject trailing/over-range `a9fd286a`, large eval stack `4c2aa385`, charge builtins before executing `99fccca5`, always-on UPLC fuzzer `42f38d85`.
  - **Network adversarial audit** (2026-06-19) + remediation: egress watchdog, per-bearer protocol allow-set, handshake timeout, clean-end-on-violation `0cf634bc`..`bbc794b3`.
  - Big **principles/architecture cleanup**: single CEK stepper `f70a5261`, defensive byte[] copies, retire MmappedUtxo `54db7f97`, move native BLS/Schnorr into `.sodium` `ba450836`, dead-code/null-sentinel sweeps.
  - **Raspberry-Pi / no-nix Linux bundle** cross-built from any host `bba42762` + patchelf-relocatable `b1daba20`.
  - **bean-index** indexer scaffolded `72e6983b` and largely built out (block-fold ingest, query layer, CIP-14/67/25/68 token metadata, Kupo/Ogmios/UtxoRPC surfaces).
- **What broke / was hard:** Structured N2C reject encoding (`HardForkApplyTxErr`) needed several oracle round-trips to get the deployed Conway-native inner types right `dde7d03c`/`a42d03ff`. An off-heap A/B that came back a *net loss* and was honestly recorded as such `7cce95cd`.
- **Interesting files touched:** `node-app/sync/` (M8-net), `crypto/` (dalek batch, Blake2b backend), `tx-fuzzer/` (new), `plutus-uplc/` (DoS), `bean-index/` (new), dist scripts.
- **Presentation-worthy moment:** **Full from-genesis validation in 37.5 minutes with zero conservation violations** (`1a6adbb7`) — and, on the same day, a node bundle you can run on a Raspberry Pi.
- **Evidence:** `3a28e072` `796b8607` `4c7b4499` `1a6adbb7` `21bf3fbf` `72e6983b` `b1daba20`

## Day 14 — 2026-06-20 (Saturday)
- **Main goal:** Land bean-index as a turn-key indexer (Kupo/Ogmios/UtxoRPC + DeFi/NFT adapters), keep squeezing sync/forge perf, and add SMASH + ADA Handle resolution.
- **Commits:** 74
- **What started working:**
  - bean-index goes turn-key: live N2N follow + BlockStore + N2C submit + WS firehose `325d03fe`; Kupo HTTP API `950a7348`; production DEX/NFT adapters (Minswap V2, SundaeSwap V3, jpg.store V3) `d32e537f`; Ogmios WebSocket firehose `ff367050`; binary protobuf UtxoRPC `e164d6ea`; **ADA Handle resolution** `b96ad170`; **SMASH stake-pool metadata** `74bdb1fc`.
  - **Perf:** persist the ImmutableDb offset index (skip full rescan on open) `9a3e8d3d`; turbo bulk-chunk download bypassing the ChainSync header limit `92434d9a`; **cache σ per epoch — ~50% forge-latency win** `c5de8fb1`; sharded UTxO fold + dalek batch in network sync.
  - **Validation-only mainnet baseline: ~23 min full mainnet compute** `e9d43131` (M6 endgame).
  - ggplot2 forge-metrics + diffusion-timeline analysis panels.
- **What broke / was hard:** Real mainnet data exposed adapter bugs (SundaeSwap + jpg.store) fixed against live data `6ce9fc56`.
- **Interesting files touched:** `bean-index/` (Kupo/Ogmios/UtxoRPC, adapters, SMASH, ADA Handle), `storage/` (offset index), `node-app/sync/` + `forge/` (perf), `analysis/` (R plotting).
- **Presentation-worthy moment:** Day 14 and **still shipping** — a full indexer with Kupo/Ogmios/UtxoRPC compatibility and real DEX adapters, plus a ~23-minute full-mainnet validation baseline. The arc isn't winding down.
- **Evidence:** `325d03fe` `950a7348` `c5de8fb1` `e9d43131` `b96ad170` `74bdb1fc`

---

## "First X" moments (commit + date)

| First X | Commit | Date | Note |
|---|---|---|---|
| First CBOR encode/decode | `f8491a2e` | 2026-06-07 | Canonical unsigned-integer codec, test-first (the first code commit). |
| First network handshake | `9d034e4e` | 2026-06-07 | N2N handshake against live Preview, ~33 min after the empty repo. |
| First chain-sync | `e9aa92f6` | 2026-06-07 | Follow the Preview tip; decode a Conway header. |
| First block parsed | `7db153e9` | 2026-06-07 | Fetch + decode a real Preview block (M1 block-fetch). |
| First ledger validation | `411d0fa8` | 2026-06-07 | Load snapshot UTxO; validate blocks forward (M2). |
| First KES code | `f2acfbad` | 2026-06-07 | Sum6KES over BouncyCastle Ed25519. |
| First VRF code | `c41b5467` | 2026-06-07 | Praos VRF bound to libsodium-vrf via FFM. |
| First leader election | `8a035003` | 2026-06-07 | Praos leader-election math. |
| **Forge pipeline assembled** | `48eb70e6` | 2026-06-07 | `BlockForge` assembles a block ~12 h after the empty repo — **not yet node-adoptable** (see next row) and VRF on the wrong draft variant. |
| **First block ADOPTED by a stock node (M3.5 gate, devnet)** | `9f4a5f86` / `a9b09ff7` | 2026-06-08 | A stock cardano-node adopts bean's block byte-for-byte (devnet); the `a9b09ff7` fix is what made it adoptable. |
| **First block ADOPTED by the PUBLIC network (koios)** | (ADR-0017 build) | 2026-06-18 | BEAN2 block 4,393,074 (slot 115,095,930) lands on the canonical Preview chain — the only externally-verified "first block". |
| First Preview interaction | `9d034e4e` | 2026-06-07 | The handshake is itself the first live Preview contact (M1 was all-Preview from the start). |
| First Plutus conformance pass | `e4f46715` | 2026-06-09 | 13/17 example tests pass on the CEK machine. |
| First 100% UPLC conformance | `72423490` | 2026-06-12 | Full 999/999 (with budget at `ce2b91cf`). |
| First cardano-cli submit through bean (M4.2 gate) | `176f045e` | 2026-06-08 | Stock cardano-cli submits a Conway tx; txids match. |
| First pool registered through bean (M4.5 gate) | `aac898ea` | 2026-06-09 | BEAN stake pool registered on Preview via bean's socket. |

## Milestone -> date -> commit map

| Milestone | Reached | Commit |
|---|---|---|
| Repo scaffold (Day 1) | 2026-06-07 | `9135bb9a` |
| M1 talk & follow (handshake/chain-sync/block-fetch) | 2026-06-07 | `9d034e4e` / `e9aa92f6` / `7db153e9` / `fae7b6e7` |
| M2 validating relay (phase-1 + rewards + relay) | 2026-06-07 | `411d0fa8` / `36c7229e` / `7fe4f0e4` |
| M3 block-producing SPO (KES/VRF/forge) | 2026-06-07 | `49b71a19` / `48eb70e6` / `626709aa` |
| M3.5 gate — stock node adopts our block | 2026-06-08 | `9f4a5f86` |
| M3.x — TxSubmission2 diffusion | 2026-06-08 | `c914a34b` / `68fe614b` |
| M4 N2C (handshake/LocalTxSubmission/LSQ/TxMonitor/ChainSync) | 2026-06-08 | `88efb894` / `f980fbd0` / `59da3aa8` |
| M4.2 gate — cardano-cli submit through bean | 2026-06-08 | `176f045e` |
| M4.5 gate — pool registered through bean | 2026-06-09 | `aac898ea` |
| M5 Plutus phase-2 — 100% UPLC conformance | 2026-06-12 | `72423490` / `ce2b91cf` |
| M5 phase-2 integration (ScriptContext + mempool) | 2026-06-14 | `25e1ef5d` |
| M6 off-heap storage | 2026-06-08 / 2026-06-10 | `b634dd04` / `6ed7d960` |
| M6 in-node Mithril verify + download | 2026-06-15 / 2026-06-16 | `602498d2` / `c27ccf24` |
| M6 van Rossem cross-fork soak | 2026-06-12 | `25cf43d2` |
| M6 G1 nonce fix (live) | 2026-06-17 | `d2ddc509` |
| M7.0 era-agnostic / Dijkstra foundation | 2026-06-11 | `d0b498ae` |
| M8 full sync from genesis (Byron/TPraos, validating) | 2026-06-17..19 | `0362e13e` / `24f45670` / `f664d5e5` / `3a28e072` / `1a6adbb7` |
| bean-index (Kupo/Ogmios/UtxoRPC indexer) | 2026-06-19..20 | `72e6983b` / `950a7348` / `d1d8f85c` |

## Caveats / UNKNOWN
- **No git tags exist** (`tags.txt` is empty); milestone boundaries are inferred from commit subjects (which conveniently carry `M1`/`M2`/`Mn` markers and gate-PASSED notes).
- "First X" dates use the *master* history. With 2537 commits across all branches vs 1185 on master, some first-attempts happened on feature branches and were squashed/rebased onto master — so a master commit is the *integration* point, occasionally a few hours after the original feature-branch work.
- "First Preview interaction" is conflated with the first handshake; the logs don't record a separate earlier TCP-connect-only event, so the handshake commit (`9d034e4e`) is the earliest verifiable live-Preview contact.
- Per-day commit counts are from `commits_per_day.txt`; timezone is +09:00 throughout (the author's local time), so "Day N" boundaries are local-midnight.


---


<!-- ===== SOURCE FILE: architecture.md ===== -->

# cardano-bean — Architecture & Block-Production Path

A high-performance **Cardano node in idiomatic Java 25 LTS**, built ground-up in
~2 weeks with Claude Code. Repo history: first commit `9135bb9a` (2026-06-07) →
tip `1eae7e00` (2026-06-20), **1185 commits** across 19 Gradle modules.

Design pillars (from the root `CLAUDE.md`):
- Bootstrap from a **Conway ledger snapshot** (Amaru's strategy); never implement Byron-as-consensus (a small `ledger-byron` exists only for genesis/multi-era *replay* cross-checks).
- Settled block bytes live **on disk** (`ImmutableDb` keeps only an offset index on heap); the UTxO is laddering **off-heap** via `MemorySegment`/mmap (`RawUtxoStore`).
- The many concurrent network mini-protocols run on **virtual threads**.
- We build our own CBOR/mux/storage; **crypto is only ever from vetted libraries** (BouncyCastle + native libsodium/blst via the Foreign Function & Memory API).

---

## Module-by-module table

Dependencies flow downward only (`cbor` is the leaf; `node-app` is the composition root). Mechanically gated by `make verify-rules` (native-access confinement, dependency-direction).

| Module | Purpose | Key classes | Why it mattered for the first block | Evidence (paths) |
|---|---|---|---|---|
| **cbor** | Hand-rolled CBOR codec. Zero-copy reads over `MemorySegment`; preserves original bytes for hashing (tag 24). | `CborReader`, `CborWriter`, `CborDecoder`, `CborDiagnostic` | Every wire message and every hashed structure is CBOR; the **tag-24 byte preservation** is what makes block/header hashes match a real node byte-for-byte. | `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:236` (`readCborInCbor`), `CborWriter.java:186` |
| **crypto** | Pure-JVM crypto over BouncyCastle. No native deps. | `Blake2b`, `Ed25519`, `Sum6Kes` (KES), `OperationalCert`, `Secp256k1`, `SchnorrBip340`, `Sha3` | KES `Sum6Kes` **signs the header_body**; `Blake2b` produces every hash (block id, body hash, pool id); `Ed25519` is the KES leaf + opcert authorization. | `crypto/src/main/java/com/zw3rk/bean/crypto/Sum6Kes.java:110`, `Blake2b.java`, `OperationalCert.java` |
| **crypto-ffi-sodium** | The **sole** native-downcall leaf (FFM). Confined here per ADR-0008. | `SodiumVrf` (libsodium-vrf, draft-03 80B proof), `Bls12381` (blst), `SchnorrBip340Native`, `Ed25519BatchNative`, `SodiumEd25519`, `SodiumLibrary` | The block's **VRF certificate** (`SodiumVrf.prove`/`proofToHash`) and the node-correct live Ed25519 verify (`SodiumEd25519`) come from here. Without the VRF there is no leadership and no header. | `crypto-ffi-sodium/.../SodiumVrf.java`, `Bls12381.java`, `SodiumEd25519.java` |
| **network-mux** | The 8-byte Ouroboros mux SDU framing + per-mini-protocol channel demux over a `MuxBearer`. | `SduHeader`, `Mux`, `MuxChannel`, `MuxBearer`, `StreamBearer`, `MiniProtocolId` | Multiplexes Handshake/ChainSync/BlockFetch/KeepAlive over one socket — the transport every byte of the first block travelled over. | `network-mux/.../SduHeader.java:53`, `MiniProtocolId.java:23` |
| **network-protocols** | All N2N + N2C mini-protocol codecs & client/server state machines. | `handshake/Handshake`, `chainsync/ChainSync(+Client)`, `blockfetch/BlockFetch(+Client)`, `txsubmission2/TxSubmission2`, `keepalive/KeepAlive`, `localstatequery/*`, `localtxsubmission/*`, `localchainsync/*`, `localtxmonitor/*`, `peerselection/*` | The handshake negotiates the version; ChainSync delivers the header; BlockFetch delivers the block bytes — the wire path that **found and pulled the chain we forge onto**. | `network-protocols/.../handshake/Handshake.java:65`, `chainsync/ChainSyncClient.java`, `blockfetch/BlockFetchClient.java` |
| **storage** | On-disk settled store + off-heap UTxO. | `ChainDb`, `ImmutableDb` (offset index on heap, bytes on disk), `VolatileDb`, `RawUtxoStore` (sorted mmap index over raw TxOut bytes), `IndexSegment` | `ChainDb.addBlock` is the tip-linking append the forge writes into; `ChainDb.tip()` gives the parent hash + block number for the new header. | `storage/.../ChainDb.java`, `ImmutableDb.java`, `RawUtxoStore.java` |
| **ledger-conway** | Conway phase-1 ledger: UTxO/UTXOW, mempool, snapshot loading, Praos nonces. | `LedgerState`, `LedgerValidator`, `Mempool`, `Phase2Validator`, `ProtocolParams`, `PraosNonces`, `SnapshotLoader`, `ConwayTx`, `ConwayOutputCodec`, `UtxoEntry`, `RawTx`, `BlockBody` | Supplies σ (relative stake) and η (epoch nonce) seeds from the snapshot, the mempool body the block carries, and `PraosNonces` evolution across epoch boundaries. | `ledger-conway/.../PraosNonces.java`, `Mempool.java`, `SnapshotLoader.java`, `ConwayOutputCodec.java:270` |
| **ledger-byron** | Byron genesis/era *replay* only (not consensus). Used for from-genesis multi-era cross-checks. | `ByronBlock`, `ByronTx`, `ByronGenesisUtxo`, `ByronObft`, `ByronAddress`, `Base58` | Not on the block-production path; lets the multi-era witness/UTxO replay validate against mainnet history. | `ledger-byron/.../ByronBlock.java`, `ByronGenesisUtxo.java` |
| **ledger-api** | Vestigial DIP seam (a single enum). | `BootstrapMode` | None directly; a thin boundary type. | `ledger-api/.../BootstrapMode.java` |
| **consensus** | Praos consensus: header validation, leader election, **block forging**. | `BlockForge`, `ForgeLoop`, `LeaderElection`, `HeaderValidator`, `NonIntegral`, `FixedPoint`, `SlotClock`, `ChainOrder`, `MultiPeerSelection`, `SegwitBlock` | **This is the forge.** `LeaderElection.isLeader` decides the slot; `BlockForge` builds + KES-signs the header_body; `ForgeLoop.forgeSlot` orchestrates VRF→KES→assemble→append. | `consensus/.../BlockForge.java:174`, `ForgeLoop.java:174`, `LeaderElection.java:73`, `SlotClock.java` |
| **plutus-uplc** | UPLC/CEK evaluator for phase-2 (999/999 conformance). | `CekMachine`, `Builtins`, `BuiltinCostModel`, `CostModel`, `CostingFun`, `ExBudget`, `UplcFlatDecoder`, `UplcFlatEncoder`, `UplcParser` | Not needed for the *first* (phase-1) block; required for phase-2 script enforcement. Notable: **1-based de Bruijn** end-to-end. | `plutus-uplc/.../CekMachine.java:128`, `UplcFlatDecoder.java` |
| **node-app** | The composition root + all entry points. | `FullNodeMain`, `Main`, `NodeFollower`, `HeaderMonitor`, `BlockValidator`, `forge/{ProducerService,BlockProducer,ForgeService,PoolKeys,ForgeServeMain}`, `localclient/NodeToClientServer`, `relay/RelayServer` | Wires snapshot + follow loop + mempool + producer + N2N diffusion + N2C server into one node — turns "talk & follow" into "produce & diffuse". | `node-app/.../FullNodeMain.java:309`, `NodeFollower.java`, `forge/ProducerService.java:159` |
| **bean-wallet** | A TUI wallet that talks to bean over N2C (submit/query). | `wallet/App` | Off the block path; an N2C client used to fund/register the pool. | `bean-wallet/.../wallet/App.java` |
| **bean-index** | Optional history/analytics indexer (ADR-0011) + an oracle cross-check soak. | `index/BeanIndexMain`, `index/OracleSoakMain` | Leaf consumer; the node never depends on it. | `bean-index/.../index/BeanIndexMain.java` |
| **tx-fuzzer** | Adversarial tx-admission fuzzer for the N2C/N2N mempool paths. | `fuzzer/FuzzerMain` | Hardening only; proves a strict mempool never admits a fundamentally invalid tx. | `tx-fuzzer/.../fuzzer/FuzzerMain.java` |
| **testkit** | Shared test fixtures/helpers (test-only). | (test support) | Underpins the TDD gate (rules 0/4/8). | `testkit/src/main/java/...` |
| **benchmark** | JMH micro-benchmarks + perf drivers. | `benchmark/.../perf/BeanPerfMain`, `perf/ClusterDiffusionMain` | Perf measurement of the forge/follow/diffuse paths. | `benchmark/.../perf/BeanPerfMain.java` |
| **buildSrc** | Gradle Kotlin-DSL build conventions (Java 25 toolchain, spotless, per-module `--enable-native-access`). | (convention plugins) | Builds everything; enforces the native-access grants. | `buildSrc/` |

---

## Entry points (`main` methods)

Found via `git grep -l 'static void main'`. The two that matter for a node:

| Entry class | Path | Role |
|---|---|---|
| **`FullNodeMain`** | `node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:309` | **The production node** (`make node`). Follows the chain, diffuses the mempool over N2N TxSubmission2, serves N2C, and (with `--producer`) **forges blocks**. The single composition root. |
| `Main` | `node-app/src/main/java/com/zw3rk/bean/node/Main.java:34` | The original M1 "talk & follow" entry (`make run NETWORK=preview`): connect, follow the tip, persist raw blocks. |
| `forge/ForgeServeMain` | `node-app/.../forge/ForgeServeMain.java` | Standalone devnet forge driver (single static η, σ=1) — the M3.5 cross-check precursor; `FullNodeMain --producer` supersedes it with live η/σ. |
| `SnapshotMain` | `node-app/.../SnapshotMain.java` | `make snapshot`: download + verify a Mithril Conway snapshot. |
| `localclient/LocalNodeMain` | `node-app/.../localclient/LocalNodeMain.java` | N2C-only local node. |
| (others) | `node-app/.../{sync,replay,bench}/*`, `bean-wallet`, `bean-index`, `tx-fuzzer`, `benchmark` | Sync probes, replay/decode benchmarks, wallet, indexer, fuzzer, perf. |

---

## Flow diagram (real class/method names)

The generic node lifecycle mapped onto the actual code. Block production is the `--producer` branch that runs on a virtual thread *alongside* the follow loop, both writing the shared `ChainDb`.

```
  config (--network/--snapshot/--producer/--pool-keys ...)
    └─ FullNodeMain.parseArgs → NodeConfig                              [FullNodeMain.java:131]
         │
  node startup
    ├─ NativeCrypto.requireLibsodiumEd25519()  (CRY-1 accept set)      [FullNodeMain.java:322]
    ├─ ChainDb(new ImmutableDb(...), k=2160)                           [FullNodeMain.java:353]
    ├─ Mempool.witnessesValid → setFullValidation (after snapshot)     [FullNodeMain.java:357,425]
    ├─ loadSnapshotBundle → SnapshotLoader.{loadChainPoint,Nonces,
    │                         Epoch,PoolDistr,ProtocolParams}          [FullNodeMain.java:276]
    ├─ RawUtxoStore (off-heap UTxO) + SnapshotUtxo (live overlay)      [FullNodeMain.java:379,403]
    ├─ HeaderMonitor armed (Praos η, opcert, KES, leadership)          [FullNodeMain.java:464]
    └─ NodeToClientServer.start() (N2C socket)                         [FullNodeMain.java:523]
         │
  ── follow path (NodeFollower.follow on the main thread) ──
    ├─ N2N handshake     HandshakeClient.negotiate(HANDSHAKE)          [NodeFollower.java:190]
    │                    (Handshake.proposeVersions, initiatorOnly=false → "I also serve")
    ├─ chain-sync        ChainSyncClient.findIntersect / sendRequestNext / receiveNext
    │                    → RollForward(header) decoded by BlockHeader.decode   [NodeFollower.java:294-323]
    ├─ block-fetch       BlockFetchClient.fetchRange(from,to) (batched, pipelined)  [NodeFollower.java:436]
    ├─ ledger/UTxO       chainDb.addBlock(...) then ledger.applyBlock(point, raw)   [NodeFollower.java:742,764]
    │                    (BlockSink = SnapshotUtxo + mempool prune + governance + ledger-state tracker)
    └─ header monitor    HeaderMonitor.check(header) → evolves η across epochs       [HeaderMonitor.java:255]
         │
  ── producer path (ProducerService.start on a virtual thread, when --producer) ──
    ├─ slot/leader (VRF) ForgeLoop.forgeSlot: BlockForge.evaluateVrf(slot, η, vrfSk)
    │                                          + LeaderElection.isLeader(value, σ, f)   [ForgeLoop.java:178]
    ├─ block construction BlockForge.body(mempool txs) + bodyHash + headerBody(...)     [ForgeLoop.java:204-220]
    ├─ KES signing/CBOR  BlockForge.forgeHeader(headerBody, kesKey, period)
    │                    = Sum6Kes.sign(headerBody) ‖ [header_body, kes_signature]      [BlockForge.java:179]
    │                    BlockForge.assembleBlock → [7, conway_block] (ns8 header arm 6) [ForgeLoop.java:223-247]
    ├─ append            ChainDb.addBlock(new Block(...)) (tip-linked, synchronized)    [ForgeLoop.java:254]
    └─ submission/diffusion
                         RelayServer (inbound) + MultiPeerFollower duplex (outbound)
                         serve ChainDbChainReader → peers ChainSync/BlockFetch it back  [FullNodeMain.java:528,1032]
         │
  Preview observes block  ─ a stock cardano-node adopts it byte-for-byte (M3.5 gate)
```

---

## How a block gets born

The exact ordered code path from a led slot to an appended, diffusible block. The producer thread (`ProducerService.start`, `node-app/.../forge/ProducerService.java:217`) ticks once per slot; on a led slot it walks through `BlockProducer.produce` → `ForgeLoop.forgeSlot`.

| # | Step | Class/method (file:lines) | What it does | Why it matters |
|---|------|---------------------------|--------------|----------------|
| 0 | Per-slot tick | `ProducerService.start` loop (`forge/ProducerService.java:227-316`) | Each wall-clock slot: check `mayForge` (caught-up + tip-accepted + era-supported gate), capture the mempool body, call `producer.produce(clock)`, then drain + diffuse. | The slot-aligned driver; sleeps to the next slot boundary so the forge is on-time. |
| 1 | Pick η for the slot's epoch | `BlockProducer.produce` (`forge/BlockProducer.java:143-163`) | Resolves the epoch nonce η — from the **follow's live η** (`FollowEpochNonce`, the network's) on a real chain, or self-maintained `PraosNonces.tickEpoch` on a sole-producer devnet. Skips the slot if the follow hasn't reached this epoch yet. | A stale η produces a block the network rejects. The "two η sources" split is the G7 correctness fix. |
| 2 | Look up σ | `BlockProducer.produce` (`forge/BlockProducer.java:164`) via memoized `sigmaForEpoch` (`FullNodeMain.java:1426`) | This pool's relative active stake σ for the epoch, from the live `LedgerStateTracker` per-epoch frozen distribution (memoized once per epoch — ~649 pools else re-aggregated each slot). | σ is the leadership threshold input; σ=0 ⇒ leads nothing (correct before stake activation). |
| 3 | Evaluate the VRF | `ForgeLoop.forgeSlot` step 1 → `BlockForge.evaluateVrf` (`ForgeLoop.java:178`, `BlockForge.java:125`) | Computes VRF input `Blake2b256(word64BE(slot) ‖ η)`, then `SodiumVrf.prove` + `proofToHash` → the 80B proof + 64B output. | The cryptographic lottery ticket; deterministic per (slot, η, key). |
| 4 | Decide leadership | `BlockForge.isLeader` → `LeaderElection.isLeader` (`ForgeLoop.java:179`, `LeaderElection.java:73`) | `leaderValue = bytesToNatural(Blake2b256("L" ‖ vrfOutput))`; leads iff `leaderValue/2^256 < 1−(1−f)^σ`, decided exactly in `FixedPoint`/`NonIntegral.taylorExpCmp`. **σ≤0 guard precedes the f≥1 shortcut.** Not a leader ⇒ return empty. | Bit-for-bit agreement with `cardano-ledger checkLeaderNatValue`, even in the boundary band. |
| 5 | KES evolution window | `ForgeLoop.forgeSlot` step 2 + `evolveTo` (`ForgeLoop.java:189-194,277`) | Maps the slot to a KES period; if it's outside `[currentPeriod, maxKesEvolutions)` skip (a spent period can't re-sign; ≥62 ⇒ network rejects `KESAfterEndOCERT`). Otherwise evolve the key forward (consuming/zeroizing spent material). | Forward security: the KES key is the only mutable state, confined + synchronized. |
| 6 | Chain position | `ForgeLoop.forgeSlot` step 3 (`ForgeLoop.java:198-200`) | `chainDb.tip()` → next block number, parent hash (null at genesis) for the header's `prev_hash`. | A block must link onto the current tip or it orphans. |
| 7 | Build the body | `BlockForge.body(bodyTxs)` + `bodyHash` (`ForgeLoop.java:204-205`, `BlockForge.java:88,193`) | Assembles the 4 parallel segments (bodies, witness sets, aux map, invalid indices) byte-exactly from each tx's preserved raw CBOR; `bodyHash` = `Blake2b256` of the 4 segment hashes concatenated. | The header commits to this hash + size; must match `hashAlonzoTxSeq`. |
| 8 | Encode header_body | `BlockForge.headerBody(...)` (`ForgeLoop.java:208`, `BlockForge.java:140`) | CBOR-encodes the 10-field `header_body` array (block#, slot, prev, issuer vkey, vrf vkey, vrf_cert=[output,proof], body size, body hash, opcert=[hot vkey,seq,period,σ], [major,minor=67]). | These exact bytes are what KES signs and what the network re-hashes. |
| 9 | KES-sign + assemble header | `BlockForge.forgeHeader` → `Sum6Kes.sign` (`ForgeLoop.java:221`, `BlockForge.java:179`, `Sum6Kes.java:110`) | KES-signs the header_body CBOR (448B `Sum6KES Ed25519 Blake2b_256` sig); wraps `[header_body, kes_signature]`. | The signed representation is the M3.5 byte-exact cross-check. |
| 10 | Assemble + hash the block | `BlockForge.assembleBlock` + `Blake2b.hash256(header)` (`ForgeLoop.java:223,230`) | `[header, txBodies, txWitnessSets, aux, invalid]`; block identity hash = Blake2b-256 over the **full header CBOR** (not just header_body — else a real node's prev-hash linkage check trips). | Hashing the full header is the gotcha that made a stock node accept our blocks. |
| 11 | Era-wrap | `ForgeLoop.forgeSlot` (`ForgeLoop.java:231-247`) | ns8 header = `[6, #6.24(header)]` (Conway telescope arm); block = `[7, conway_block]` (HardFork union arm). | The HardFork envelope a peer's decoder expects. |
| 12 | Append | `ChainDb.addBlock(new ChainDb.Block(...))` (`ForgeLoop.java:254`) | Links on `prevHash == tip.hash()` (synchronized); returns false if the tip moved under us. | Atomic tip read + key evolve + append; concurrent pools race here, one wins. |
| 13 | Fold η forward | `BlockProducer.produce` (`forge/BlockProducer.java:167-180`) | On self-maintained η, folds the forged block's VRF output + prev-hash into `PraosNonces.applyBlock` — exactly as a follower derives η from the header. | Keeps η correct into the next epoch for sole producers. |
| 14 | Drain + diffuse | `onForged` consumer (`FullNodeMain.java:1458-1469`) | `diffusion.register(...)`, then `mempool.remove(included)` so the txs aren't re-forged. Peers pull the new block over the duplex N2N serve paths (`RelayServer` / `MultiPeerFollower` duplex). | The block reaches the network; a stock node adopts it (M3.5/M3.x). |

---

## Network layer & mini-protocol inventory

**Transport:** the 8-byte big-endian mux SDU header (`network-mux/.../SduHeader.java`) frames every payload: `u32 transmission_time(µs)` ‖ `u16 (M-bit<<15 | mini_protocol_id)` ‖ `u16 length`. `Mux`/`MuxChannel`/`MuxBearer` demux the conversation-id field onto per-protocol channels; each mini-protocol runs on its own **virtual thread**.

| Protocol | Mux id | Side | Implementing classes |
|---|---|---|---|
| **Handshake** | 0 | N2N | `handshake/Handshake`, `HandshakeClient`, `HandshakeServer`, `VersionData`, `HandshakeResult` |
| (TxSubmission) | 1 | N2C legacy | — (not used; N2C tx submit is via id 6) |
| **ChainSync** | 2 | N2N | `chainsync/ChainSync`, `ChainSyncClient`, `ChainSyncServer`, `ChainSyncResponder`, `BlockHeader`, `EraHeaderPoint` |
| **BlockFetch** | 3 | N2N | `blockfetch/BlockFetch`, `BlockFetchClient`, `BlockFetchServer`, `BlockFetchRequest`, `BlockView` |
| **TxSubmission2** | 4 | N2N | `txsubmission2/TxSubmission2`, `TxSubmission2Client`, `TxSubmission2Server`, `TxProvider`, `TxConsumer` |
| **LocalChainSync** | 5 | N2C | `localchainsync/LocalChainSyncServer` |
| **LocalTxSubmission** | 6 | N2C | `localtxsubmission/LocalTxSubmission`, `LocalTxSubmissionClient/Server`, `LocalTxSubmitHandler` |
| **LocalStateQuery** | 7 | N2C | `localstatequery/LocalStateQuery`, `LocalStateQueryServer/Handler`, `LocalStateQueryMessage` |
| **KeepAlive** | 8 | N2N | `keepalive/KeepAlive`, `KeepAliveClient`, `KeepAliveServer` |
| **LocalTxMonitor** | 9 | N2C | `localtxmonitor/LocalTxMonitor`, `LocalTxMonitorServer/Client/Handler` |
| **PeerSharing** | 10 | N2N | `peersharing/PeerSharing`, `PeerSharingClient/Server`, `PeerAddress` |

Mux ids are enumerated in `network-mux/.../MiniProtocolId.java:23` (the N2C ids are noted as comments there since they belong to the N2C bearer, not the N2N enum). Peer selection/governor (`peerselection/*`) curates a stake-weighted, DNS-resolved ledger-peer set for the multi-peer follow.

**Handshake facts** (`handshake/Handshake.java`): `propose=[0,{vn=>data}]`, `accept=[1,vn,data]`, `refuse=[2,reason]`, `queryReply=[3,table]`; `versionData (v≤10)=[magic, initiatorOnly]`, `(v≥11)=[magic, initiatorOnly, peerSharing, query]`. Map keys are written ascending (canonical). A diffusing outbound connection must propose `initiatorOnly=false` ("I also serve") or the peer never pulls our forged blocks (the DIFF-1 fix).

---

## Serialization / CBOR layer

`cbor` is a from-scratch codec (no library dependency). Highlights:

- **Zero-copy reads** over `java.lang.foreign.MemorySegment` (`CborReader.readByteString`/`readCborInCbor` return slices, not copies).
- **CBOR-in-CBOR tag 24 byte preservation** (`CborReader.java:236`, `CborWriter.java:186`): the inner bytes are returned/stored verbatim, never re-encoded — *essential* because Cardano block/header hashes are computed over exactly those bytes. This is "Cardano spec meets Java reality": a re-encode would change the hash.
- **Indefinite-length containers**: the reader returns negative counts for indefinite arrays/maps and callers loop on `tryReadBreak()` (e.g. `Handshake.decodeProposal`, `readVersionList`).
- **Iterative `skipValue()` with a heap work-stack** (`CborReader.java:275`): a recursive skip blew the JVM stack on hostile deeply-nested input — a `StackOverflowError` is an `Error` that escapes `catch (RuntimeException)` and could kill the node. The work-stack lives on the heap, bounded by input size; `MAX_NESTING_DEPTH = 65536` clears all real Cardano nesting while still tripping a nesting bomb with a clean `CborException`.
- **Decode leniency to match the Haskell ledger, not the CDDL** (`ConwayOutputCodec.java:270`): a value encoded as `[coin, {}]` (empty multiasset) is decoded as ada-only because such outputs are *on-chain* (Preview slot 114551628) and cardano-node accepts them — rejecting would wedge the follower. Conversely Conway is kept strict where the ledger is strict (0-quantity output assets rejected).

---

## Crypto layer

Split across two modules to confine native access (ADR-0008). **No primitive is ever hand-rolled** (rule 10).

**`crypto` (pure-JVM, BouncyCastle):**
- `Blake2b` — Blake2b-256 (hashes) + Blake2b-224 (addresses, pool ids).
- `Ed25519` — sign/verify (KES leaf + opcert).
- `Sum6Kes` — `Sum6KES Ed25519 Blake2b_256`, **our composition** over BouncyCastle Ed25519 (the documented MMM scheme, *not* a primitive). Recursive sum-tree (level 0 = Ed25519 leaf); 448B signature; forward-secure `update` consumes/zeroizes spent key material; `serialize`/`deserialize` match cardano-base's `rawSerialiseSignKeyKES` so a `cardano-cli`-generated `kes.skey` loads directly.
- `OperationalCert` — the opcert `[hot vkey, seq, kes period, cold sig]`.
- `Secp256k1` (ECDSA, canonical low-S) + `SchnorrBip340` (BIP340) — Plutus builtins, BC composition.
- `Sha3`, `Blake2s` — auxiliary hashes.

**`crypto-ffi-sodium` (native via FFM, the only native leaf):**
- `SodiumVrf` — `crypto_vrf_ietfdraft03_*` (proof **80B**, output 64B), what StandardCrypto's `PraosVRF` puts on the wire (verified vs a live Conway node). The block's VRF certificate.
- `SodiumEd25519` — cofactorless, node-correct live verify (libsodium); the live volatile-window accept set (CRY-1).
- `Bls12381` — G1/G2 + pairing + hash-to-curve via supranational/blst (`libblst`), byte-identical to cardano-base by construction. Plutus `bls12_381_*`.
- `SchnorrBip340Native`, `Ed25519BatchNative` — native libsecp256k1 Schnorr; ed25519-dalek `verify_batch` for settled-history replay (2–3× faster, identical accept set, never on the live window).

---

## Notes / unknowns

- `testkit`/`benchmark`/`buildSrc` are infrastructure (test fixtures, JMH, Gradle conventions); not on the runtime block path.
- The phase-1 *enforcement* flip (CONS-2 G3) and Praos header-validation *enforcement* (G3) are gated on divergence-clean soaks; the live default is monitor-mode (`HeaderMonitor`/`BlockValidator` log divergences without rejecting) — see `lode/roadmap.md`.
- Exact `Mux`/`MuxBearer` internal frame-pump line numbers were not transcribed here (the SDU header codec at `SduHeader.java` is the load-bearing part for the presentation).


---


<!-- ===== SOURCE FILE: code_excerpts.md ===== -->

# cardano-bean — Code Excerpts

Eight presentation-friendly excerpts that show the real engineering: the wire
format meeting Java, the consensus math, the forge, and the bugs that "should
not have worked but did." Every excerpt is verbatim from the source; line ranges
and introducing commits are cited. (Repo: 1185 commits, 2026-06-07 → 2026-06-20.)

---

### Excerpt: The forge loop — how a block gets born, step by step

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/ForgeLoop.java:174-274`
- **Commit introduced:** `8ac517c3` (2026-06-10) — extracted into the dedicated `consensus` module (ADR-0009)
- **Why it's cool/important:** This single `synchronized` method *is* block production. VRF leadership → KES window → chain position → body → KES-signed header → era-wrap → tip-linked append, with per-stage telemetry. The comment at step 6 is the M3.5 gotcha that made a stock cardano-node accept our blocks: hash the **full header CBOR**, not just the header_body.

```java
  public synchronized Optional<Forged> forgeSlot(
      long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff, List<RawTx> bodyTxs) {
    long t0 = System.nanoTime(); // forge-stage telemetry: split slot→bytes into vrf/kes/enc/append
    // 1. Leadership: evaluate the slot VRF and test the leader value against the stake threshold.
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, epochNonce, vrf.secretKey());
    if (!BlockForge.isLeader(cert, sigma, activeSlotCoeff)) {
      return Optional.empty();
    }
    // 2. KES window: the slot's period must lie within the opcert's evolution window ...
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long keyPeriod = blockKesPeriod - opcert.kesPeriod();
    if (keyPeriod < kesKeyPeriod || keyPeriod >= maxKesEvolutions) {
      return Optional.empty();
    }
    evolveTo((int) keyPeriod);
    // 3. Chain position from the current tip: next block number, and the parent's hash ...
    Optional<StoredBlock> tip = chainDb.tip();
    long blockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    byte[] parentHash = tip.map(StoredBlock::hash).orElse(null);
    // 4. Body from the supplied transactions (empty list ⇒ empty block) ...
    BlockBody body = BlockForge.body(bodyTxs);
    byte[] bodyHash = BlockForge.bodyHash(body);
    // 5. Assemble and KES-sign the header_body at the key's (now evolved) period, then the block.
    byte[] headerBody =
        BlockForge.headerBody(blockNo, slot, parentHash, issuerColdVkey, vrf.verificationKey(),
            cert, body.size(), bodyHash, opcert, protocolMajor, protocolMinor);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, kesKeyPeriod);
    byte[] block = BlockForge.assembleBlock(header, body);
    // 6. The block's identity hash is Blake2b-256 over the *full* header CBOR ([header_body,
    // kes_signature]) ... Hashing only header_body here would keep our own chain self-consistent
    // but trip a real node's UnexpectedPrevHash check.
    byte[] hash = Blake2b.hash256(header);
```

---

### Excerpt: The 8-byte mux SDU header — big-endian, M-bit, in 14 lines

- **File:** `network-mux/src/main/java/com/zw3rk/bean/network/mux/SduHeader.java:53-80`
- **Commit introduced:** `96784eeb` (2026-06-07) — day one
- **Why it's cool:** The whole Ouroboros multiplexing layer rests on this 8-byte frame. The `responder` flag is the high bit of the protocol-id field (`M-bit << 15`); the transmission time is a u32 that Java's `int` happily holds as a negative number — and that's *fine*, every 32-bit pattern is valid (note in the record's Javadoc). A `record` with `encode()`/`decode()` is the whole codec.

```java
  /** Encode to a fresh 8-byte array. */
  public byte[] encode() {
    byte[] out = new byte[SIZE];
    int conv = (responder ? 0x8000 : 0) | (protocolId & 0x7FFF);
    out[0] = (byte) (transmissionTimeMicros >>> 24);
    out[1] = (byte) (transmissionTimeMicros >>> 16);
    out[2] = (byte) (transmissionTimeMicros >>> 8);
    out[3] = (byte) transmissionTimeMicros;
    out[4] = (byte) (conv >>> 8);
    out[5] = (byte) conv;
    out[6] = (byte) (length >>> 8);
    out[7] = (byte) length;
    return out;
  }

  /** Decode from {@code src} starting at {@code off}; requires 8 bytes. */
  public static SduHeader decode(byte[] src, int off) {
    if (src.length - off < SIZE) {
      throw new MuxException("SDU header needs " + SIZE + " bytes");
    }
    int ts = ((src[off] & 0xFF) << 24) | ((src[off + 1] & 0xFF) << 16)
           | ((src[off + 2] & 0xFF) << 8) | (src[off + 3] & 0xFF);
    int conv = ((src[off + 4] & 0xFF) << 8) | (src[off + 5] & 0xFF);
    int len = ((src[off + 6] & 0xFF) << 8) | (src[off + 7] & 0xFF);
    return new SduHeader(ts, conv & 0x7FFF, (conv & 0x8000) != 0, len);
  }
```

---

### Excerpt: N2N handshake — propose versions, and "I also serve"

- **File:** `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/Handshake.java:89-116`
- **Commit introduced:** `9d034e4e` (2026-06-07) — day one
- **Why it's important:** The first conversation with any peer. `propose = [0, {versionNumber => versionData}]` with map keys in ascending order (canonical CBOR). The `initiatorOnly` flag carries a subtle, load-bearing meaning: an outbound connection that proposes `initiatorOnly=false` is telling the peer "I also serve" — which is what lets a peer pull our **forged blocks** back over the same connection (the DIFF-1 fix; without it forged blocks never reached the relays we dialed).

```java
  public static byte[] proposeVersions(
      long networkMagic, int minVersion, int maxVersion, boolean initiatorOnly, int peerSharing) {
    if (minVersion < MIN_VERSION || maxVersion < minVersion) {
      throw new IllegalArgumentException("invalid version range " + minVersion + ".." + maxVersion);
    }
    VersionData self = new VersionData(networkMagic, initiatorOnly, peerSharing, false);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(TAG_PROPOSE); // MsgProposeVersions tag
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) { // ascending => canonical map keys
      w.writeUInt(v);
      writeVersionData(w, v, self);
    }
    return w.toByteArray();
  }

  /** Encode one version's data, choosing the arity that matches the version. */
  public static void writeVersionData(CborWriter w, int version, VersionData data) {
    if (version >= PEER_SHARING_FROM) {          // v≥11: [magic, initiatorOnly, peerSharing, query]
      w.writeArrayHeader(4)
          .writeUInt(data.networkMagic()).writeBool(data.initiatorOnly())
          .writeUInt(data.peerSharing()).writeBool(data.query());
    } else {                                      // v≤10: [magic, initiatorOnly]
      w.writeArrayHeader(2).writeUInt(data.networkMagic()).writeBool(data.initiatorOnly());
    }
  }
```

---

### Excerpt: CBOR-in-CBOR tag 24 — preserve the bytes, never re-encode

- **File:** `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:231-242`
- **Commit introduced:** `f8491a2e` (2026-06-07) — day one
- **Why it's important (Cardano spec meets Java reality):** Cardano wraps headers and blocks in CBOR tag 24 (`#6.24(bstr .cbor ...)`), and **block/header hashes are computed over exactly those wrapped bytes**. If you decode-then-re-encode (even canonically), the bytes — and the hash — change, and a real node rejects you. So the reader returns a **zero-copy `MemorySegment` slice** of the original bytes. This one decision is why decode leniency elsewhere can never corrupt a hash.

```java
  /**
   * Read a CBOR-in-CBOR item — tag 24 wrapping a byte string — and return the inner encoded bytes
   * as a zero-copy slice. The original bytes are preserved (never re-encoded), which is essential:
   * Cardano block/header hashes are computed over exactly these bytes.
   */
  public MemorySegment readCborInCbor() {
    long tag = readTag();
    if (tag != 24) {
      throw new CborException("expected CBOR-in-CBOR tag 24 but found tag " + tag);
    }
    return readByteString();
  }
```

Paired writer (`CborWriter.java:182-190`): `writeCborInCbor` stores the inner bytes **verbatim** so a consumer can hash them exactly — `writeTag(24); writeBytes(innerCbor);`.

---

### Excerpt: Praos leader election — the σ≤0-before-f≥1 ordering

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/LeaderElection.java:58-89`
- **Commit introduced:** `8a035003` (2026-06-07) — day one
- **Why it's cool/subtle:** A pool with stake σ leads slot s iff `leaderValue/2^256 < 1 − (1−f)^σ`, an *irrational* threshold decided exactly in the ledger's `FixedPoint` substrate via `taylorExpCmp` — bit-for-bit with `cardano-ledger checkLeaderNatValue`, even in the razor-thin boundary band. The funny/important detail: the two early-return guards **must** be in this order. Probability `p = 1−(1−f)^σ` is 0 when σ≤0 (zero stake never leads, even at f=1) but 1 when f≥1 with positive stake. Swap the guards and a zero-stake pool would "lead" every slot at f=1.

```java
  /** The leader value: {@code bytesToNatural(Blake2b256("L" ‖ vrfOutput))}. */
  public static BigInteger leaderValue(byte[] vrfOutput) {
    byte[] tagged = new byte[1 + vrfOutput.length];
    tagged[0] = LEADER_TAG;
    System.arraycopy(vrfOutput, 0, tagged, 1, vrfOutput.length);
    return new BigInteger(1, Blake2b.hash256(tagged)); // unsigned 256-bit
  }

  public static boolean isLeader(BigInteger leaderValue, Ratio sigma, Ratio f) {
    if (sigma.compareTo(Ratio.ZERO) <= 0) {
      return false;                         // σ ≤ 0 ⇒ p = 0, never leads — even at f = 1
    }
    if (f.compareTo(Ratio.ONE) >= 0) {
      return true;                          // f ≥ 1 with σ > 0 ⇒ p = 1, always leads
    }
    // c = ln(1 − f) < 0;  x = −σ·c > 0
    FixedPoint c =
        NonIntegral.ln(FixedPoint.ONE.subtract(FixedPoint.ofRational(f.numerator(), f.denominator())));
    FixedPoint x =
        FixedPoint.ofRational(sigma.numerator(), sigma.denominator()).negate().multiply(c);
    FixedPoint recipQ = FixedPoint.ofRational(CERT_NAT_MAX, CERT_NAT_MAX.subtract(leaderValue));
    return NonIntegral.taylorExpCmp(TAYLOR_BOUND, recipQ, x) == NonIntegral.CompareResult.BELOW;
  }
```

---

### Excerpt: KES signs the header_body — forward-secure Sum6KES over Ed25519

- **File:** `consensus/src/main/java/com/zw3rk/bean/consensus/BlockForge.java:139-186` (with `crypto/.../Sum6Kes.java:110`)
- **Commit introduced:** `49b71a19` (2026-06-07) for `BlockForge`; `f2acfbad` (2026-06-07) for `Sum6Kes`
- **Why it's important:** The header is `[header_body, kes_signature]`, and the KES key signs the **CBOR bytes of the 10-field header_body array** (`Praos/Header.hs`). `Sum6Kes` is *our composition* (the MMM sum-tree over BouncyCastle Ed25519, 448B sig) — never a hand-rolled primitive (rule 10). Note the exact field order of `vrf_cert = [output, proof]` and `operational_cert = [hot_vkey, seq, kes_period, cold_sig]`; byte-exact agreement with a stock node is the M3.5 devnet cross-check.

```java
  /** Encode the 10-field Conway {@code header_body} — the bytes the KES key signs. */
  public static byte[] headerBody(long blockNumber, long slot, byte[] prevHash, byte[] issuerVkey,
      byte[] vrfVkey, VrfCert vrf, long blockBodySize, byte[] blockBodyHash,
      OperationalCert opcert, int protocolMajor, int protocolMinor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    w.writeUInt(blockNumber);
    w.writeUInt(slot);
    if (prevHash == null || prevHash.length == 0) { w.writeNull(); } else { w.writeBytes(prevHash); }
    w.writeBytes(issuerVkey);
    w.writeBytes(vrfVkey);
    w.writeArrayHeader(2).writeBytes(vrf.output()).writeBytes(vrf.proof());      // vrf_cert
    w.writeUInt(blockBodySize);
    w.writeBytes(blockBodyHash);
    w.writeArrayHeader(4)                                                        // operational_cert
        .writeBytes(opcert.hotKesVKey()).writeUInt(opcert.counter())
        .writeUInt(opcert.kesPeriod()).writeBytes(opcert.coldSignature());
    w.writeArrayHeader(2).writeUInt(protocolMajor).writeUInt(protocolMinor);     // [protocol_version]
    return w.toByteArray();
  }

  /** Forge the header: KES-sign the {@code headerBody} and assemble {@code [header_body, kes_signature]}. */
  public static byte[] forgeHeader(byte[] headerBody, Sum6Kes.SignKey kesKey, int kesPeriod) {
    byte[] kesSignature = Sum6Kes.sign(kesKey, kesPeriod, headerBody);
    return new CborWriter().writeArrayHeader(2)
        .writeEncoded(headerBody).writeBytes(kesSignature).toByteArray();
  }
```

---

### Excerpt: "Should not have worked but did" #1 — the nonce double-fold guard

- **File:** `node-app/src/main/java/com/zw3rk/bean/node/HeaderMonitor.java:264-272` (state at `:113`, set at `:427`)
- **Commit introduced:** `d2ddc509` (2026-06-17) — the G1 root-cause fix
- **Why it's the best war story:** For weeks the live producer's epoch nonce η was wrong *the instant it crossed a live epoch boundary* (~82% header divergences, 0 forges) — and it was **invisible** to every offline test, because those replayed blocks strictly in order. The math was all correct. The bug: the follow loop **re-delivers** blocks (catch-up→live overlap, batch re-fetch), and each redelivery **double-folded** the same VRF output into the evolving/candidate nonce, corrupting the next epoch's η. The fix is *one line of state and a three-line guard* — skip any header at or before the last folded slot. A live producer was needed to reproduce it.

```java
    // Idempotency guard: the follow loop can re-deliver a block already folded (catch-up→live
    // overlap, batch re-fetch). Re-folding would double-count this header's VRF contribution into
    // the evolving/candidate nonce and corrupt the next epoch nonce η — so skip a header at or
    // before the last folded slot. (The block was already validated on its first delivery; no re-log.)
    if (slot <= lastFoldedSlot) {
      return true;
    }
```

…and after a header is folded into the nonces (`HeaderMonitor.java:427`):

```java
    lastFoldedSlot = slot;
```

Regression: `Regression_nonce_duplicate_block_double_fold` (boundary, red→green).

---

### Excerpt: "Should not have worked but did" #2 — 1-based de Bruijn, invisible to the textual corpus

- **File:** `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:111-137`
- **Commit introduced:** `72423490` (2026-06-12) — the flat-decode 1-based fix
- **Why it's a great bug:** Cardano's flat wire format and the PluC reference use **1-based** de Bruijn indices (innermost binder = 1; index 0 = a free variable, which is *invalid*). A prior 0-based CEK lookup mis-resolved every flat-decoded real script by one — yet the UPLC conformance corpus is **textual with named variables**, so it never exercised the index path and stayed green. The bug only showed up decoding real on-chain scripts. The fix bakes the convention into the environment lookup itself: index 0 returns `null` (free var), index 1 is the head.

```java
  public record CekEnvironment(CekValue head, CekEnvironment tail) {

    /** Extend the environment with a new value bound at de Bruijn index 1. */
    public CekEnvironment extend(CekValue value) {
      return new CekEnvironment(value, this);
    }

    /**
     * Look up a value by its 1-based de Bruijn index. Index 1 is the innermost (head of the
     * environment); index 0 denotes a free variable. Returns {@code null} if out of bounds.
     */
    public CekValue lookup(int deBruijnIndex) {
      if (deBruijnIndex <= 0) {
        return null;                              // index 0 = free variable (invalid)
      }
      CekEnvironment cur = this;
      for (int i = 1; i < deBruijnIndex && cur != null; i++) {
        cur = cur.tail();
      }
      return cur != null ? cur.head() : null;
    }
    public static final CekEnvironment EMPTY = null;
  }
```

---

### Bonus excerpt: decode leniency to match the ledger, not the CDDL (empty multiasset)

- **File:** `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayOutputCodec.java:263-278`
- **Commit introduced:** `bddd7fbd` (2026-06-19)
- **Why it's a good "spec meets reality":** The canonical encoding of an ada-only value is the bare coin, but some encoders emit `[coin, {}]` (an empty multiasset map), and the Haskell ledger **accepts** it — such outputs are on-chain (Preview slot 114551628). Reject it and the follower wedges on a real block. So bean decodes it as ada-only. The rule from the project memory: *loosen over-strict decode to match the ledger's leniency; don't assume the chain is wrong.* (Safe precisely because hashes are over the preserved tag-24 bytes — see the CBOR-in-CBOR excerpt.)

```java
  private static Transaction.Value decodeValue(CborReader r, boolean preConway) {
    if (r.peekMajorType() == 0) {
      return Transaction.Value.ada(r.readUInt()); // ada-only
    }
    r.readArrayHeader(); // [coin, multiasset]
    long coin = r.readUInt();
    MultiAsset multiAsset = decodeMultiAsset(r, false, preConway);
    if (multiAsset.isEmpty()) {
      // Canonically an ada-only value is the bare coin, but some encoders emit the [coin, {}] form
      // with an empty multiasset map — and the Haskell ledger accepts it (such outputs are on-chain,
      // e.g. Preview slot 114551628). Decode it as ada-only rather than rejecting the whole block.
      return Transaction.Value.ada(coin);
    }
    return new Transaction.Value(coin, multiAsset);
  }
```


---


<!-- ===== SOURCE FILE: goal_oriented.md ===== -->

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


---


<!-- ===== SOURCE FILE: funny_failures.md ===== -->

# Bugs, Bloopers, and Reality Checks

*Evidence pack for "Zero to One in Two Weeks: Adventures in /goal-Oriented Development"*

> Every story below is backed by a real commit, a regression test, a postmortem,
> or a memory note. No bug is dramatized beyond what the evidence says.

---

## The thesis: the best bugs were invisible to the tests that passed

The recurring theme of this project — and the most useful thing to say on stage —
is this:

**The bugs that mattered were the ones the green test suite could not see. They
only showed up against brutal external reality: the live network, a real on-chain
script, or a stock-node oracle.**

The pattern repeats with almost comic regularity:

- **999/999 UPLC conformance — and still decoded the wrong builtin.** The
  conformance corpus addresses builtins *by name*; real on-chain scripts carry
  *numeric flat tags*. A whole class of bugs lived in the gap between the two.
  (Stories 4 and 3.)
- **"Validating relay — done." It validated the mempool, not the chain.** The
  validators existed, were unit-tested, and were simply never wired into the
  follow loop. A grep, not a test, found it. (Story 9.)
- **Catch-up replay was clean; a live producer diverged 82% of the time.** The
  diagnostic that "confirmed G1 clean" fed η from a correct seed in-order with no
  duplicates — exactly the case that *couldn't* reproduce the bug. (Story 2.)
- **A no-aux wallet send reconciled perfectly — because two different 1-byte
  encodings happened to coincide.** The bug only bit transactions *with*
  auxiliary data. (Story 7.)
- **An empty-asset map is "malformed" per the CDDL — and sitting on-chain.**
  Matching the spec instead of the real ledger's leniency wedged the follower.
  (Story 5.)

If there is one slide to keep, it is: *green tests prove you match your own
assumptions. Only reality proves you match the world.*

---

## The Stories

### 1. The orphaned first block — "a node that could forge a block the network would accept, and then didn't tell anyone"

- **Symptom:** On 2026-06-16, BEAN1 forged a *valid* Conway block at slot
  114954827 — the M3.5 gate had already proven a stock cardano-node adopts bean's
  blocks byte-for-byte. The block was added to bean's own ChainDb. Then nothing.
  The canonical chain's block 4387560 belonged to a different pool, and Koios
  never saw bean's hash. First diagnosed as a "lost height battle."
- **Where:** `lode/plan/n2n-multipeer-diffusion.md` §1; `lode/decisions/0017-unified-n2n-diffusion-layer.md`.
- **Root cause:** It was worse than a lost height battle — *the block never
  reached the network at all.* N2N block propagation is **pull-based**: a peer
  only learns your block by running *its* ChainSync against *your*
  ChainSyncServer. `FullNodeMain` → `NodeFollower` ran **only initiator roles**
  (follow + push mempool) and **no responders** on its connection. bean had a
  ChainSyncServer/BlockFetchServer (in `RelayServer`) and a follow client (in
  `NodeFollower`), but each was only *half* of a duplex connection — and never the
  same connection. There was simply no socket on which any peer could ask bean for
  its chain.
- **Fix:** ADR-0017 — converge the three half-implementations (`NodeFollower`,
  `MultiPeerFollower`, `RelayServer`) onto one per-connection duplex bundle,
  `N2nDuplex`, that serves the chain back over the *same* outbound connection bean
  already dials (diffusion behind NAT, no inbound listener needed). Mempool
  diffusion got the same treatment earlier (`b52bd8f0`, "follow as a full-duplex
  peer so the network pulls our mempool"); a regression pins it
  (`d5a07418` / `Regression_outbound_diffusion_advertises_responder`).
- **Why it's funny / the lesson:** We spent enormous effort proving a stock node
  *would* adopt our blocks, and then shipped a node with no mouth. The hardest
  part of block production turned out not to be the cryptography — it was
  remembering to answer the phone.
- **Slide version:** "We built a node that could forge a block the whole network
  would accept — and then didn't tell anyone."
- **Evidence:** slot 114954827, block 4387560; `lode/decisions/0017-unified-n2n-diffusion-layer.md`;
  `lode/plan/n2n-multipeer-diffusion.md` §1; commits `b52bd8f0`, `d5a07418`, `9fd3df77`.

---

### 2. The nonce double-fold — invisible to every replay test, fatal to a live producer

- **Symptom:** A producer bootstrapped from a Preview snapshot at epoch 1329,
  caught up to epoch 1330 perfectly clean (0 header divergences), crossed the
  1330→1331 epoch boundary **live**, and then **~82% of epoch-1331 headers**
  (217 of ~265) failed Praos VRF verification — headers the rest of the network
  accepted. Result: **0 forges across ~13 hours and 8 staked pools**, because a
  node with a wrong epoch nonce can't even confirm its own leadership.
- **Where:** `node-app/.../node/HeaderMonitor.java`; memory
  `g1-eta-wrong-live-boundary.md`; regression
  `Regression_nonce_duplicate_block_double_fold`.
- **Root cause:** *Not* the Praos nonce math — every component matched
  ouroboros-consensus. The bug was a missing **idempotency guard** in
  `HeaderMonitor.check()`. The follow loop re-delivers some blocks (catch-up→live
  overlap, batch re-fetch, a roll-forward over already-seen blocks), and re-folding
  a duplicate **double-counts its VRF contribution** into the evolving candidate
  nonce. Exactly three duplicates (slots 114957347 / 114960545 / 114962626) fell
  inside epoch 1330's candidate-tracking window, so η(1331) = candidate ⭒
  lastEpochBlock came out wrong — and a wrong η fails *every* header's VRF. Epoch
  1330 stayed clean only because its η came straight from the snapshot's *frozen*
  candidate, not from bean's own accumulation. The `LedgerStateTracker` already had
  this exact guard; the nonce monitor didn't.
- **Fix:** a `lastFoldedSlot` guard mirroring `LedgerStateTracker` (master
  `d2ddc509`, "idempotency guard in HeaderMonitor nonce evolution (G1)"), plus
  `Regression_nonce_duplicate_block_double_fold` (folds across a 0→1 boundary with
  a deliberately duplicated block; red→green) and a HeaderMonitor idempotency test.
  After redeploy: epoch 1331 went from 82% divergence to **0**.
- **Why it's funny / the lesson:** We had *proven G1 clean* — across 5 Preview
  boundaries — in a report. But that validation used catch-up replay plus a seeded
  nonce diagnostic, which feeds η from a correct seed, in order, with no
  duplicates: the one shape of input that structurally *cannot* trigger the bug.
  You can't test your way to confidence in a path your test harness can't even
  produce.
- **Slide version:** "Our nonce passed every replay test. Then a real producer
  crossed an epoch boundary and got it wrong 82% of the time — because the live
  network delivers the same block twice and we counted it twice."
- **Evidence:** master `d2ddc509`; `Regression_nonce_duplicate_block_double_fold`;
  memory `g1-eta-wrong-live-boundary.md`; contradicts (and corrects)
  `lode/reports/2026-06-16-oracle-match-validation.md`.

---

### 3. The de Bruijn off-by-one — and the commit that deliberately introduced it

- **Symptom:** Real flat-decoded on-chain scripts mis-evaluated *every* bound
  variable. Invisible to the entire textual UPLC conformance corpus.
- **Where:** `plutus-uplc/.../CekMachine` + `UplcFlatDecoder` + `UplcParser.toDeBruijn`;
  regression `Regression_flat_debruijn_one_based_eval`.
- **Root cause:** UPLC de Bruijn indices are **1-based** on the Cardano flat wire
  (innermost binder = 1, index 0 = a free variable — the PluC reference even
  rejects index 0). The flat decoder kept the 1-based wire index, but the CEK
  environment was switched to look variables up **0-based** — an off-by-one on
  every variable resolution. The textual conformance corpus uses *named* variables,
  so it never exercised the index path at all.
- **Fix:** make 1-based the convention end-to-end (`72423490`, "complete builtins
  + 1-based de Bruijn -> 100% UPLC conformance"); regression
  `Regression_flat_debruijn_one_based_eval` flat-encodes `[(lam x x) 42]` and an
  outer-binder case, decodes, and asserts the bound value resolves.
- **Why it's funny / the lesson:** The git history is the punchline. Commit
  `56fd2b6b` is literally titled *"cek: switch to 0-based de Bruijn indexing (PluC
  convention)"* — a confident, deliberate change to the wrong convention. The
  named-variable corpus stayed green the entire time. It took feeding bean a real
  binary script to discover we'd been resolving the wrong variable on every lookup.
- **Slide version:** "We confidently committed 'switch to 0-based de Bruijn
  indexing' — and conformance stayed 100%, because the test corpus uses names, not
  indices."
- **Evidence:** commits `56fd2b6b` (introduced) → `72423490` (fixed);
  `Regression_flat_debruijn_one_based_eval`; CLAUDE.md "de Bruijn convention".

---

### 4. Invented builtin flat tags — 999/999 conformance, wrong builtin on real scripts

- **Symptom:** Real on-chain validators decoded the **wrong builtin** and
  mis-evaluated — surfacing downstream as cryptic `Cannot apply value of type: Con`
  errors. UPLC conformance was a perfect 999/999 the whole time.
- **Where:** `plutus-uplc/.../UplcAst.BuiltinFunction`; memory
  `bean-data-cbor-gaps.md`; `lode/research/plutus/builtin-flat-tags.md`; regression
  `Regression_builtin_flat_tags`.
- **Root cause:** bean's builtin tag enum had drifted into an **invented numbering
  scheme** that diverged from the canonical Plutus `DefaultFun` `Flat` instance
  from **tag 16 onward**: tag 16 decoded as `sha2_256` instead of
  `lessThanByteString`; tag 48 as `serialiseData` instead of `mkPairData`; the
  secp/BLS region was shifted; phantom `*_AGGREGATE` entries squatted on tags
  73–77; a duplicate `lessThanByteString` at 91–92 pushed multi-scalar-mul to
  97/98. The conformance corpus addresses builtins **by name**, so `byIndex(tag)`
  — the flat decoder's only consumer — was *never exercised against a real tag*.
- **Fix:** renumber to the canonical `DefaultFun` map (`0ef39e90`, "fix builtin
  flat tags to canonical DefaultFun encoding"); park the non-canonical helpers on
  sentinel tags ≥ 200. `Regression_builtin_flat_tags` hard-codes the canonical
  0..100 tag table transcribed from upstream `IntersectMBO/plutus` and asserts
  every tag resolves correctly, round-trips, is unique, and that the exact
  historical mis-tags can never reappear.
- **Why it's funny / the lesson:** A 999-case, 100%-green conformance suite gave
  total false confidence in the one subsystem it structurally could not reach. The
  fix's regression test is essentially "please, for the love of all that is holy,
  use the real numbers." Differential-*decoding* real scripts (compare the decoded
  term, not just the eval result) is what finally caught it.
- **Slide version:** "100% UPLC conformance, and we still ran the wrong builtin on
  real scripts — the corpus uses names, the chain uses numbers, and our numbers
  were made up."
- **Evidence:** commit `0ef39e90`; `Regression_builtin_flat_tags`; memory
  `bean-data-cbor-gaps.md`; `lode/research/plutus/builtin-flat-tags.md`.

---

### 5. The empty multiasset — when the spec says "malformed" but the chain says "fine"

- **Symptom:** The block follower **wedged**: it crash-looped on one specific
  Preview block (slot 114551628, block 4371921), frozen behind the tip. It also
  manifested confusingly as apparent coin-control / tx rejections downstream of the
  frozen ledger.
- **Where:** `ledger-conway/.../ConwayTx.decodeValue`; memory
  `conway-decode-leniency.md`; regressions
  `Regression_preview_114551628_empty_multiasset_value` /
  `Regression_empty_multiasset_output_value`.
- **Root cause:** A Conway output value can be encoded in the `[coin, multiasset]`
  form with an **empty** asset map — `[coin, {}]` — which is just ada, and it *is*
  on-chain on Preview. bean's decoder threw "output value with an empty multiasset
  is malformed" (faithfully following the strict CDDL). The Haskell ledger is
  **lenient** on decode: a value that's "non-canonical" was still accepted at
  submission and is therefore on-chain, and rejecting it on decode wedges every
  follower.
- **Fix:** decode an empty multiasset as `Transaction.Value.ada(coin)`
  (`bb462b99`, "decode an empty-multiasset output value as ada (unwedge
  follower)"), preceded by the failing test (`1c56ff72`). An empty *inner* asset
  map (a policy with zero assets) is still correctly rejected — Conway requires ≥1
  asset per policy.
- **Why it's funny / the lesson:** The instinct on a "malformed/corrupt block"
  crash is *"the chain is wrong."* It never is — the chain accepted it at
  submission, so it's canon by definition. The rule of thumb that came out of this:
  when the follower crashes on a block, decode the dumped bytes and *loosen* your
  decoder to match the Haskell ledger's leniency, don't assume the network is
  broken. (Bonus: the exact same fix had to be re-applied on a diverged branch,
  `436355c`, which had branched before the fix landed.)
- **Slide version:** "The CDDL said that block was malformed. The block was on the
  chain. The CDDL does not get a vote."
- **Evidence:** Preview slot 114551628 / block 4371921; commits `1c56ff72` (red) →
  `bb462b99` (green); regression
  `Regression_preview_114551628_empty_multiasset_value`; memory
  `conway-decode-leniency.md`.

---

### 6. The σ ≤ 0 vs f ≥ 1 ordering — "the VRF puzzle was actually leadership"

- **Symptom:** A header validation failure that *looked exactly like* a VRF
  decode/proof-size bug. A long debugging stretch was spent chasing the
  cryptography.
- **Where:** `ledger-conway/.../LeaderElection.isLeader`; memory
  `leader-election-sigma-zero-ordering.md`.
- **Root cause:** Not the VRF. With the full proof and input hex compared
  byte-for-byte between the direct check and the decoded path, the VRF verified
  perfectly identically. The real bug: `isLeader` checked the `f >= 1 → true`
  shortcut **before** the `sigma <= 0 → false` guard. Leader probability is
  `p = 1 − (1−f)^σ`, which at σ = 0 is 0 for *any* f (including f = 1) — a
  zero-stake pool must never lead. The guards were in the wrong order.
- **Fix:** reorder so `σ ≤ 0` is checked first (`153a650c`, "ledger: zero-stake
  pool never leads, even at f=1"); regression assertion (σ=0, f=1) added to
  `LeaderElectionTest`.
- **Why it's funny / the lesson:** Hours lost staring at native crypto because a
  stale DEBUG line ("vrf present=false") from *before* an earlier proof-size fix
  was still on screen, pointing the finger at the VRF. The actual bug was three
  lines of boolean ordering. The takeaway baked into the memory note: when a
  decoded-vs-direct crypto check diverges, compare the *full bytes of every
  argument* before blaming the native call — if the args are identical, your bug is
  downstream.
- **Slide version:** "The VRF puzzle wasn't the VRF. It was an `if` in the wrong
  order — and a stale debug line that kept us looking at the wrong file."
- **Evidence:** commit `153a650c`; `LeaderElectionTest`; memory
  `leader-election-sigma-zero-ordering.md`.

---

### 7. The min-fee off-by-one — a bug that hid behind a coincidence

- **Symptom:** bean computed a min-fee of 175533 lovelace for a transaction the
  network accepted at 175489 — exactly **1 byte too large** (Preview minFeeA = 44,
  so +1 byte = +44 lovelace). In enforce mode that is a **false-reject**: a
  self-inflicted chain split. Crucially, the no-aux wallet send had reconciled
  *perfectly*, so the bug hid for a while.
- **Where:** `ledger-conway/.../ConwayBlockBody.BlockTransaction.size()`; memory
  `wallet-send-pipeline-and-fee-size.md`; regression
  `Regression_min_fee_size_excludes_is_valid`.
- **Root cause:** bean sized the transaction for the fee as
  `[body, wits, is_valid (, aux)]`. The Cardano ledger sizes it via
  `toCBORForSizeComputation` (Alonzo `Tx.hs`): a **fixed 3-element**
  `[body, wits, aux/null]` that **excludes `is_valid`** and **always** carries the
  auxiliary slot (CBOR `null` when absent). For a tx *without* aux the two forms
  coincide — the `is_valid` byte and the `null` byte are each exactly 1 byte — so
  the no-aux send reconciled and the bug was invisible. For an **aux-bearing** tx,
  bean's stray `is_valid` byte made it 1 byte too large.
- **Fix:** size as the 3-element `toCBORForSizeComputation` form (`5ea9c935` /
  `77e4fc7b`, "size tx for min-fee as [body,wits,aux/null], drop is_valid");
  regression `Regression_min_fee_size_excludes_is_valid` builds an aux-bearing tx
  and asserts the size excludes the `is_valid` byte. Surfaced by the real-Preview
  replay baseline (`ca3fd0bf`).
- **Why it's funny / the lesson:** Two completely different encodings produced the
  identical byte count for the common case, so the wrong implementation passed
  every test that happened to use a transaction without metadata. The bug was a
  single CBOR field in the wrong size formula — and it was masked by an arithmetic
  coincidence (1 == 1) rather than by being correct.
- **Slide version:** "Our fee math was wrong by one byte — and it passed every
  test, because the wrong byte and the right byte both happen to be one byte."
- **Evidence:** 175533 vs 175489; commits `5ea9c935` / `77e4fc7b`, baseline
  `ca3fd0bf`; regression `Regression_min_fee_size_excludes_is_valid`; memory
  `wallet-send-pipeline-and-fee-size.md`.

---

### 8. The rewards σ-drift — a bug that only fires several epochs after bootstrap

- **Symptom:** Sporadic (~0.9%) leader-election header divergences — a "σ too low"
  miss — appearing a *few epochs after* bootstrapping from an older snapshot. The
  reviewer flagged it as the last producer-spine gap; the user's verdict was simply
  "this shouldn't be drifting."
- **Where:** `node-app/.../FullNodeMain.buildLedgerStateTracker` +
  `ledger-conway/.../LedgerState`; memory `g1c-rewards-nesbcur-seed-fix.md`;
  regression `Regression_nesbcur_seed_block_count_drift` + `BlockCountSeedDriftIT`.
- **Root cause:** The snapshot bootstrap seeded `nesBprev` (the previous epoch's
  per-pool block counts) but there was **no `seedBlocksThisEpoch`** — `nesBcur`
  (the current epoch's blocks so far) was silently discarded. A Mithril snapshot
  sits near the *end* of its epoch, so `nesBcur` already holds almost the whole
  epoch's blocks. At the first boundary the rotation `nesBprev ← nesBcur` carried
  an **empty** count; the reward calculation two epochs later read ~0 blocks for
  every pool and under-credited rewards proportionally. Rewards are a per-pool,
  non-uniform addition to active stake, so they nudge the σ *ratio* low for exactly
  the pools that earned the most — producing the sporadic near-threshold leadership
  miss several epochs out. A *recent* snapshot hid it entirely.
- **Fix:** add `LedgerState.seedBlocksThisEpoch(Map)` and wire
  `FullNodeMain` to seed it (`9aecf893`). Proof in hard numbers
  (`BlockCountSeedDriftIT`, two consecutive snapshots): without the seed, bean's
  post-boundary `nesBprev` collapses to **0**; with it, 3336 → 3362, matching the
  oracle.
- **Why it's funny / the lesson:** A reward-accounting bug with a *multi-epoch
  fuse* — it lies dormant through bootstrap and the first epoch, then detonates as
  a tiny, intermittent, near-impossible-to-correlate leadership miss days later.
  And it was hidden by the most natural thing to test with: a fresh, recent
  snapshot. Distinct from the nonce double-fold (story 2): a wrong η fails *every*
  VRF check; a wrong σ flips only the small near-threshold fraction.
- **Slide version:** "We discarded the current epoch's block counts at bootstrap.
  Nothing broke for two epochs. Then leadership started quietly drifting — and only
  if you bootstrapped from an old snapshot."
- **Evidence:** commit `9aecf893`; `BlockCountSeedDriftIT`,
  `Regression_nesbcur_seed_block_count_drift`; memory
  `g1c-rewards-nesbcur-seed-fix.md`.

---

### 9. "Validating relay — done." It validated the mempool, not the chain.

- **Symptom:** CLAUDE.md confidently marked M2 ("validating relay") and M3.5 as
  **done**. A security audit found `make node` performed **no header or block
  validation** on the live follow path at all.
- **Where:** `node-app/.../FullNodeMain` → `NodeFollower.follow`; memory
  `security-audit-2026-06-12.md`; `lode/audit-2026-06-12-security.md`.
- **Root cause:** The validation code existed and was tested — it was just **never
  wired into the production follow loop.** `consensus/HeaderValidator` had *no
  production caller* (only IT/unit tests), so followed blocks got no Praos
  VRF/KES/opcert/leader checks (CONS-1). `LedgerValidator` was wired only into the
  `Mempool`; block adoption (`SnapshotUtxo.applyBlock`, `LedgerDbBlockSink`)
  applied UTxO diffs raw, gated only on the tx's own `is_valid` flag (CONS-2). And
  `fetchValidatedBlock` checked the header hash but not the body hash against
  `header.bodyHash()` (CONS-3). Net result: a malicious upstream relay could feed a
  fabricated chain. The gap was found by **grep + reading source**, not by a test.
- **Fix:** a 14-commit remediation branch wired body-hash checks, mempool
  hardening, and block validation in **monitor mode** (log, don't halt) — with a
  hard-won sequencing insight: naively flipping strict validation on with
  frozen/incomplete chain state turns accept-divergences into *reject*-divergences
  that **halt the node on a valid mainnet block** — worse than the original gap.
  Full Praos header *enforcement* was deliberately staged behind a live-oracle soak
  (the G1/G3 gates).
- **Why it's funny / the lesson:** The single most important property of a
  "validating relay" — that it validates — was an unwired dependency injection. A
  green test suite told us the validators worked; nobody had a test asserting they
  were *called*. "Done" is a claim about behavior, not about the existence of code.
- **Slide version:** "Our 'validating relay' validated the mempool and trusted the
  entire chain. The validators existed, passed their tests, and were never called."
- **Evidence:** memory `security-audit-2026-06-12.md`;
  `lode/audit-2026-06-12-security.md`; CONS-1/2/3; branch
  `security/audit-2026-06-12-fixes`.

---

## Honourable mentions (one-liners, all evidence-backed)

- **The duplex deadlock cousin.** A tx submitted over N2C sat in the mempool
  forever because bean handshook as `InitiatorOnly` — so the public relay treated
  it as a sync-only leaf and *never started its tx-submission consumer*, verified
  by a `[txsub]` trace showing **zero** `RequestTxIds`. Same root family as the
  orphaned block: bean was only ever half of a duplex connection. (memory
  `n2n-diffusion-needs-duplex.md`; commits `b52bd8f0`, `2d7dd1e`.)
- **Three bugs you only find from genesis.** Running a from-genesis sync on a
  fresh network (magic 164) surfaced three latent bugs at once — SlotTime, the
  protocol-version enactor, and a snapshot query state — none of which the
  snapshot-bootstrap path ever exercised. (commit `67f54c02`, "from-genesis
  hardening — three bugs found running magic-164 live".)
- **The `is_valid` trust fall.** bean trusted the transaction's own `is_valid`
  flag and only checked collateral when `is_valid=false`, never re-running phase-2
  itself on admit/forge — a malicious peer could lie. (TX-1/TX-2,
  `security-audit-2026-06-12.md`.)
- **The CBOR depth cap that rejected valid scripts.** bean capped CBOR nesting at
  1024 on the block-decode path, but Conway's native-script decoder has *no* depth
  limit — so a >1024-deep native script the node accepts would **wedge every bean
  follower.** Fixed by making the decoder iterative (work-stack), not Java
  recursion. (TX/CBOR-DEPTH, `second-audit-2026-06-13-findings.md`;
  `Regression_chainsync_*` family + iterative `CborReader.skipValue`.)
- **The duplicate-input set that wasn't a set.** Conway decodes input sets with
  `decodeSetEnforceNoDuplicates`; bean collected into an ArrayList with no dup
  check, so it would **admit** a duplicate-input tx the node rejects at
  deserialization. (TX-14, `second-audit-2026-06-13-findings.md`.)
- **Resume-from-the-wrong-point.** A non-wiped restart resumed the follow from the
  chain-store tip instead of the (authoritative, earlier) UTxO overlay point,
  silently *gapping* `query utxo` — funds appeared "missing" though none were lost.
  Fixed to resume from the *earlier* of the two. (memory
  `node-resume-overlay-invariant.md`; `Regression_node_resume_overlay_gap`.)

---

## How to use this section in the talk

Open with the **thesis** (green tests vs. brutal reality). Then pick the strongest
3–4 narrative arcs:

1. **The orphaned block** (story 1) — the best opener: visual, relatable, and a
   perfect "we did the hard thing and forgot the obvious thing."
2. **The nonce double-fold** (story 2) — the deepest "the test that confirmed it
   couldn't reproduce it" story; pairs with the report it contradicts.
3. **The de Bruijn off-by-one** (story 3) — the commit message *"switch to 0-based
   de Bruijn"* is a self-contained punchline, and "999/999 the whole time" lands
   the thesis hard.
4. **The min-fee coincidence** (story 7) — the tidiest "passed because 1 == 1"
   story, easy to explain to a mixed audience.

Close with **story 9** ("done" ≠ called) as the sobering note: in fast,
goal-oriented development, the dangerous bug isn't broken code — it's *correct code
that was never wired in*, hiding behind a milestone marked done.


---


<!-- ===== SOURCE FILE: metrics.md ===== -->

# cardano-bean — Metrics

A Cardano node, in Java 25, built in **~2 weeks** (2026-06-07 → 2026-06-20) with
Claude Code. This is the by-the-numbers evidence pack: the serious software
metrics first, then a few absurd-but-real numbers that are fun precisely because
they are true.

- **First commit:** 2026-06-07T11:32:31 (`9135bb9a`, *scaffold nix flake and Apache-2.0 project foundation*)
- **Latest commit:** 2026-06-20T14:26:21 (`1eae7e00`)
- **Active days:** 14
- **Commits on master:** 1,185 · **across all branches:** 2,537

*Source: `git log master` (first/last); `presentation_expose/raw/commit_count.txt`,
`commit_count_all.txt`.*

---

## 1. Commits per day

| Day | Date | Commits |
|----:|------|--------:|
| 1 | 2026-06-07 | 77 |
| 2 | 2026-06-08 | 83 |
| 3 | 2026-06-09 | 54 |
| 4 | 2026-06-10 | 158 |
| 5 | 2026-06-11 | 46 |
| 6 | 2026-06-12 | 109 |
| 7 | 2026-06-13 | 19 |
| 8 | 2026-06-14 | 98 |
| 9 | 2026-06-15 | 110 |
| 10 | 2026-06-16 | 37 |
| 11 | 2026-06-17 | 76 |
| 12 | 2026-06-18 | 50 |
| 13 | 2026-06-19 | **194** ← peak |
| 14 | 2026-06-20 | 74 |
| | **Total** | **1,185** |

- **Peak day:** 2026-06-19 with **194 commits** (the day after the first bean block
  (BEAN2) landed on the canonical chain — the day was spent hardening, soaking, and
  documenting).
- **Average:** 1,185 / 14 = **~84.6 commits/day** over active days.

*Caption: commits/day on master across the 14 active days.*
*Source: `presentation_expose/raw/commits_per_day.txt`.*

---

## 2. Java LOC growth over time (cumulative)

Per-day net change in `*.java` lines (insertions − deletions, summed from the
per-commit numstat), accumulated into a running total. This is a clean proxy for
"LOC over time" without per-day checkouts. The running total overshoots the final
`wc -l` (153,051 vs 147,302) because numstat double-counts file renames/moves and
counts lines in files later deleted — but the *shape* of the growth curve is
accurate.

| Date | Net Δ java lines | Cumulative java LOC |
|------|-----------------:|--------------------:|
| 2026-06-07 | +15,522 | 15,522 |
| 2026-06-08 |  +8,640 | 24,162 |
| 2026-06-09 | +21,091 | 45,253 |
| 2026-06-10 |  +7,781 | 53,034 |
| 2026-06-11 |  +4,899 | 57,933 |
| 2026-06-12 | +13,113 | 71,046 |
| 2026-06-13 |  +1,502 | 72,548 |
| 2026-06-14 | +18,525 | 91,073 |
| 2026-06-15 | +13,072 | 104,145 |
| 2026-06-16 |  +2,462 | 106,607 |
| 2026-06-17 |  +8,755 | 115,362 |
| 2026-06-18 |  +6,766 | 122,128 |
| 2026-06-19 | +15,779 | 137,907 |
| 2026-06-20 | +15,144 | 153,051 |

**Final live count: 909 Java files, 147,302 lines** (`wc -l` of all tracked
`*.java`). Net growth never went negative on any day — every day of the project
added more Java than it deleted.

*Caption: cumulative Java LOC by day (numstat-derived growth proxy).*
*Source: `presentation_expose/raw/git_log_numstat.tsv` (awk sum of ins−del over
`*.java` rows, accumulated); final total from `java_loc_total.txt` /
`java_file_count.txt`.*

---

## 3. Largest commits

By total lines touched (insertions + deletions):

| Lines | Files | Hash | Date | Subject |
|------:|------:|------|------|---------|
| 24,462 | 8 | `614aa0a2` | 06-15 | node-app: multi-peer flush on reaching the peer tip (fixes tip-edge freeze) |
| 24,452 | 7 | `df509c6f` | 06-15 | chore: untrack artifacts/ soak output (now gitignored) |
| 11,994 | 2,006 | `9610e161` | 06-12 | plutus-uplc: vendor current upstream conformance corpus (999/999) |
| 7,456 | 45 | `26a2b62c` | 06-09 | ledger-conway: M5.3 phase-2 validator bridge + plutus-uplc dep |
| 6,992 | 32 | `25e1ef5d` | 06-14 | M5 phase-2 — ScriptContext encoder + mempool enforcement |
| 5,774 | 59 | `d66eb05f` | 06-19 | style: google-java-format sweep (principles-cleanup) |
| 4,398 | 36 | `6b03ae6b` | 06-09 | wallet: Phase 1 — CSS theme, sidebar, layout, import dialog |
| 4,354 | 1,011 | `ce2b91cf` | 06-12 | plutus-uplc: real Plutus cost model — 999/999 budget conformance |
| 4,340 | 6 | `f1ce0da0` | 06-09 | plutus-uplc: parser, CEK evaluator, builtin implementations |

By files changed: `9610e161` (2,006 files — the vendored UPLC conformance corpus)
and `ce2b91cf` (1,011 files — the cost-model goldens) dominate; both are
*vendored upstream test vectors*, not hand-written code. The largest **code**
commit is `26a2b62c` (45 files, 7,456 lines — the phase-2 validator bridge).

*Caption: top commits by lines and by files changed.*
*Source: `git_log_numstat.tsv`, parsed with awk (sum ins+del per commit).*

---

## 4. Most-edited Java files

How many distinct commits touched each `*.java` path (top 15):

| Commits | File |
|--------:|------|
| 86 | `node-app/.../node/FullNodeMain.java` |
| 49 | `ledger-conway/.../LedgerValidator.java` |
| 49 | `ledger-conway/.../ConwayTx.java` |
| 40 | `plutus-uplc/.../Builtins.java` |
| 35 | `node-app/.../NodeFollower.java` |
| 35 | `ledger-conway/.../LedgerValidatorTest.java` |
| 35 | `ledger-conway/.../SnapshotLoader.java` |
| 28 | `plutus-uplc/.../CekMachine.java` |
| 27 | `plutus-uplc/.../UplcParser.java` |
| 27 | `ledger-conway/.../Mempool.java` |
| 26 | `plutus-uplc/.../ConformanceTest.java` |
| 23 | `bean-wallet/.../ui/WalletUiApp.java` |
| 22 | `plutus-uplc/.../UplcAst.java` |
| 22 | `node-app/.../localclient/SnapshotUtxo.java` |
| 22 | `ledger-conway/.../ConwayTxTest.java` |

`FullNodeMain.java` is the live-follow orchestrator and the busiest file by a wide
margin (86 commits) — it is where networking, ledger, consensus, and N2C all meet.

*Caption: most-frequently-edited source files (commit-touch count).*
*Source: `git_log_numstat.tsv`, awk dedup of `*.java` paths per commit.*

---

## 5. Module sizes

Live Java in each Gradle module (`git ls-files '<m>/**/*.java' | xargs wc -l`):

| Module | Java files | LOC |
|--------|-----------:|----:|
| node-app | 240 | 37,269 |
| ledger-conway | 159 | 33,705 |
| bean-index | 122 | 14,479 |
| plutus-uplc | 41 | 14,424 |
| network-protocols | 123 | 13,696 |
| bean-wallet | 71 | 12,571 |
| consensus | 39 | 4,642 |
| storage | 14 | 3,002 |
| ledger-byron | 16 | 2,086 |
| benchmark | 18 | 2,068 |
| tx-fuzzer | 11 | 2,016 |
| crypto-ffi-sodium | 11 | 1,870 |
| cbor | 12 | 1,864 |
| crypto | 15 | 1,707 |
| network-mux | 14 | 1,583 |
| ledger-api | 2 | 177 |
| testkit | 1 | 143 |
| buildSrc | 0 (Kotlin DSL) | 0 |
| **Total (Java)** | **909** | **147,302** |

**19 Gradle modules** total (the 17 Java modules above + `buildSrc` + the root
build). Dependencies flow strictly downward (enforced by `dep-direction-check`).

*Caption: per-module Java file count and LOC, sorted by size.*
*Source: `git ls-files '<m>/**/*.java' | xargs wc -l` per module.*

---

## 6. Tests

| Metric | Count |
|--------|------:|
| Test files (`*Test.java` / `*Tests.java` / `*IT.java`) | 362 |
| `@Test`-annotated methods | 1,945 |
| `@ParameterizedTest` methods | 8 |
| `@Property` (jqwik property tests) | 22 |
| Regression test files (`regression/Regression_*.java`) | 44 |

That is **~1,975 individual test methods across 362 files** — roughly **1 test
file for every 2.5 source files**, and a regression test for every bug class
found (rule 9: every bug ⇒ a failing test before the fix). The 44 regression
tests read like a changelog of every wire/ledger/Plutus corner case the live
network threw at the node (empty multiasset values, non-canonical integers,
de-Bruijn off-by-one, double-folded nonces, inline-datum spending, …).

*Caption: test inventory.*
*Source: `grep -rho '@Test' --include='*.java' | wc -l`;
`git ls-files '**/regression/Regression_*.java' | wc -l`; `test_file_count.txt`.*

---

# Tongue-in-cheek but real

Every number below is computed from the repo. They are funny *because* they're true.

## 7. Lines of Java per adopted block

The project's first block adopted onto the **canonical Preview chain** was forged by
pool **BEAN2**: height **4,393,074**, slot **115,095,930**, 2026-06-18 03:05:30 UTC
(`8bb143b0…`). At that moment the codebase was 147,302 lines of Java.

> **147,302 lines of Java to mint 1 block.**

The full koios sweep across all 20 bean-operated pools (BEAN1–10 + JAVA0–9) finds
**12 adopted blocks total**, from 7 producing pools (all BEAN; the JAVA pools and
BEAN4/5/6 have landed none). So amortised:

> **~12,275 lines of Java per adopted block** (147,302 ÷ 12).

*Source: `presentation_expose/raw/koios_first_adopted_block_sweep.txt`;
`java_loc_total.txt`.*

## 8. Commits per adopted block

1,185 commits on master, 12 adopted blocks on the canonical Preview chain:

> **~99 commits per adopted block** (1,185 ÷ 12).

*Source: `commit_count.txt`; `koios_first_adopted_block_sweep.txt`.*

## 9. "block" said 1,969 times before there was one

The word **"block" appears 1,969 times** in the Java source. The network adopted
the project's *first actual block* on **Day 12** (2026-06-18, BEAN2; Day 1 = the
first commit, 2026-06-07). For eleven days the code talked about blocks the public
network had never kept.

> **1,969 references to "block" in the code; the network adopted its first one on Day 12 of 14.**

*Source: `presentation_expose/raw/block_mentions_count.txt`; `koios_pool_blocks.txt`.*

## 10. TODOs still standing at victory

A 147k-line node, shipped to a live network, with **5 TODO/FIXME/HACK markers in
all of Java** — and 3 of the 5 grep hits are *false positives* (method names like
`mapsHostRelayToDomain`, `ipv4ConvertsToDottedSocketAddress`, and a `.sum()` call
that happen to contain the substring). The genuine survivors:

| # | File:line | The TODO |
|---|-----------|----------|
| 1 | `node-app/.../localclient/SnapshotUtxo.java:263` | "TODO: Build an address index to enable sub-linear" (by-address UTxO scan is O(table)) |
| 2 | `network-protocols/.../chainsync/ChainSyncResponder.java:42` | "(the S18 TODO)" — a tracked chain-sync responder refinement |

So: **2 real TODOs** survived to the live-block milestone (out of 5 grep hits).

*Source: `presentation_expose/raw/todos_hacks.txt` (5 lines);
`todos_hacks_count.txt`.*

## 11. Modules built to produce one block

> **19 Gradle modules** compiled and wired together to forge a single Cardano block.

CBOR codec, crypto, native-FFI crypto, mux, network protocols, storage, the Conway
ledger, Byron ledger, a ledger API seam, consensus, a UPLC/Plutus evaluator, the
node app, a wallet, an indexer, a tx-fuzzer, a testkit, and a benchmark harness —
all to put one 80-byte VRF proof and a KES signature on the wire.

*Source: `presentation_expose/raw/gradle_modules.txt` (19 `build.gradle.kts`).*

## 12. Most optimistic commit & the boldest class name

**Most optimistic commit subjects** (real, on master):

- `24f45670` — *"consensus: from-genesis TPraos VRF verification — **η₀ cracked** (M8.2)"*
  — declaring a cryptographic nonce "cracked" (in the good sense — replayed
  correctly from genesis).
- `f664d5e5` — *"docs(ledger): record the genesis-replay snapshot cross-check —
  **M8.10 gate PASSES**"*
- `3a28e072` — *"node: trustless from-genesis N2N sync orchestrator — **works live**"*
- `c4633e35` — *"docs(fuzzing): mark P-U4 (UPLC fuzzer) **done**; status → implemented"*

**Boldest class name:** `bean-wallet/.../ui/HeroBanner.java` — the node ships with
a class literally named `HeroBanner`. Runners-up in the swagger department:
`GenesisVrfReplay`, `BlockForge`, `ForgeLoop`, and a whole `forge/` package
(`BlockProducer`, `ForgeService`, `ProducerService`).

*Source: `git log --oneline master`; `git ls-files '**/*.java'`.*

## 13. Lines of crypto we did NOT write

cardano-bean's **rule 10 is LOCKED: we never implement a cryptographic
primitive.** Every primitive comes from a vetted library, and the spec for that is
in `CLAUDE.md` (the crypto-policy table):

| Primitive | Borrowed from (not ours) |
|-----------|--------------------------|
| Blake2b-256 / -224 | BouncyCastle `Blake2bDigest` |
| Ed25519 sign/verify | BouncyCastle `Ed25519Signer` + libsodium (live verify) |
| Ed25519 **batch** verify | **ed25519-dalek** `verify_batch` via FFM |
| VRF (ECVRF draft-03) | **libsodium-vrf** via FFM (`crypto_vrf_ietfdraft03_*`) |
| secp256k1 ECDSA / Schnorr | BouncyCastle EC / native libsecp256k1 |
| BLS12-381 (G1/G2, pairing, hash-to-curve) | **blst** (supranational) via FFM |

The entire `crypto` module is **1,707 lines** and `crypto-ffi-sodium` is **1,870
lines** — and *neither contains a hand-rolled primitive*. They are compositions
(KES `Sum6KES` over BouncyCastle Ed25519 — a documented scheme, not a primitive)
and thin FFM bindings to libraries cardano-base itself uses, so they are
byte-identical to the reference node by construction. The project even *deleted* an
earlier hand-rolled pure-Java BLS12-381 tower-field implementation precisely
because it was a rule-10 violation that couldn't match IETF hash-to-curve.

> The hardest, most security-critical code in a blockchain node — the crypto — is
> the code cardano-bean was most disciplined about **not** writing.

*Source: `CLAUDE.md` §"Crypto policy (rule 10) — LOCKED"; module LOC from
`git ls-files`.*

---

## Appendix — headline numbers at a glance

| Metric | Value |
|--------|------:|
| Calendar span | 14 days (2026-06-07 → 06-20) |
| Commits (master / all branches) | 1,185 / 2,537 |
| Avg commits/day (active) | ~84.6 |
| Peak commit day | 194 (2026-06-19) |
| Java files / LOC | 909 / 147,302 |
| Gradle modules | 19 |
| Test files / `@Test` methods | 362 / 1,945 |
| Regression tests | 44 |
| TODO/FIXME/HACK markers (genuine) | 5 grep hits (2 real) |
| UPLC conformance | 999/999 (100%) |
| First adopted block (BEAN2, canonical) | height 4,393,074 · 2026-06-18 03:05 UTC |
| Total adopted blocks (all 20 pools) | 12 (7 producing pools, all BEAN) |


---


<!-- ===== SOURCE FILE: tests.md ===== -->

# Tests and Confidence

How do you trust a Cardano node written from scratch in Java in ~2 weeks? You
don't trust it — you make **reality the oracle**. cardano-bean was built
test-first (CLAUDE.md rule 0: red → green → refactor), with a hard gate that
*both* positive and negative tests exist before any production line is written
(rules 4 & 8). The result is a large, multi-layered suite where the highest tier
asserts byte-for-byte agreement with the canonical Haskell node, the canonical
`uplc` evaluator, the upstream Plutus conformance corpus, and the live Preview
network.

> **Note on running the suite.** The full Gradle suite was **not run** while
> producing this document. It requires the nix dev shell and native libraries
> (libsodium-vrf, blst) and is expensive; per the task brief we report the test
> **inventory** (cheap `git`/`grep`/`find` counts) plus the **documented green
> status** recorded in `CLAUDE.md` and the project memory. To actually run it:
> `nix develop -c make test` (unit + property), `make test-integration`
> (live Preview), `make conformance-upstream`, `make pluc-diff`,
> `make onchain-diff` (see [Make targets](#4-build--test-tooling)).

---

## 1. Test inventory

Counts are from the working tree on `master` (2026-06-20), via `git ls-files`,
`find`, and `grep`.

### Headline numbers

| Metric | Count | How counted |
|---|---:|---|
| `@Test` methods | **1945** | `grep -rho '@Test' --include='*.java' . \| wc -l` |
| `@Property` methods (jqwik) | **22** | `grep -rho '@Property' --include='*.java' . \| wc -l` |
| **Total test methods** | **1967** | sum of the above |
| Unit test files (`src/test`) | 519 | `find . -path '*/src/test/*' -name '*.java'` (incl. helpers/fixtures) |
| Property test files (`src/propertyTest`) | 6 | `git ls-files '*/src/propertyTest/*.java'` |
| Integration test files (`src/integrationTest`) | 41 | `git ls-files '*/src/integrationTest/*.java'` |
| Regression tests (`…/regression/Regression_*.java`) | **44** | `git ls-files '**/regression/Regression_*.java'` |

> The 362-file figure in the brief refers to the distinct `*Test.java` /
> `*IT.java` *classes*; the raw `find` over `src/test` counts every Java file in
> the test source sets (including shared fixtures, codec helpers, and oracle
> harnesses such as `GoldenTxInfoOracle.java`, `PluC.java`), which is why the
> file totals are higher. The load-bearing numbers are the **1967 test methods**
> and the **44 regressions**.

### Per-module breakdown (test *files* by source set)

Modules are from `settings.gradle.kts`. `unit` = `src/test`, `property` =
`src/propertyTest`, `integration` = `src/integrationTest`.

| Module | unit | property | integration |
|---|---:|---:|---:|
| `cbor` | 6 | 0 | 0 |
| `crypto` | 7 | 0 | 0 |
| `crypto-ffi-sodium` | 4 | 0 | 0 |
| `network-mux` | 7 | 0 | 0 |
| `network-protocols` | 42 | 0 | 4 |
| `ledger-api` | 1 | 0 | 0 |
| `ledger-byron` | 8 | 0 | 0 |
| `ledger-conway` | 81 | 0 | 5 |
| `consensus` | 19 | 0 | 0 |
| `storage` | 7 | 1 | 0 |
| `node-app` | 99 | 0 | 23 |
| `testkit` | 0 | 0 | 0 |
| `bean-wallet` | 20 | 0 | 0 |
| `plutus-uplc` | 25 | 3 | 0 |
| `benchmark` | 7 | 0 | 0 |
| `bean-index` | 47 | 1 | 2 |
| `tx-fuzzer` | 4 | 1 | 1 |

The heaviest test investment tracks the highest-risk surfaces: `node-app`
(the full-node follow/forge/N2C path, 99 unit + 23 integration), `ledger-conway`
(Conway tx/UTxO/witness validation, 81 unit + 5 integration), and
`network-protocols` (the wire codecs, 42 unit + 4 live-Preview integration).

### Property tests (jqwik, `@Property`) — invariants, not examples

These assert *laws* over randomly-generated input:

- `plutus-uplc/.../UplcDifferentialProperties.java` — random UPLC terms must
  evaluate identically (result + budget) on bean and the PluC C reference.
- `plutus-uplc/.../UplcFuzzProperties.java` — robustness/DoS invariants
  (no crash, decode-safety, determinism, charge-before-allocate). Run via
  `make uplc-fuzz`.
- `plutus-uplc/.../PluC.java` — the PluC differential harness/oracle binding.
- `storage/.../IndexSegmentProperties.java` — mmap index-segment invariants.
- `bean-index/.../IndexProperties.java` — indexer round-trip / rollback laws.
- `tx-fuzzer/.../MempoolFuzzProperties.java` — mempool admission invariants
  under adversarial txs.

### Regression tests — 44 fixed bugs, each frozen forever (rule 9)

Every bug becomes a *failing test first*, named `Regression_<issue>_<slug>`,
committed **before** the fix (visible in `git log`). The full list lives under
`*/src/test/.../regression/`. A dozen of the most telling — each encodes a real,
subtle bug that reality caught:

| Regression test | The bug it pins |
|---|---|
| `Regression_nonce_duplicate_block_double_fold` (`node-app`) | Live follow re-delivered blocks → VRF double-folded into the evolving Praos nonce → wrong η past an epoch boundary. The single hardest consensus bug; only a live producer reproduced it. |
| `Regression_phase2_v3_spending_inline_datum` (`ledger-conway`) | Conway uses Babbage spending-datum semantics (inline ⟂ hash → `Just` for both), not Alonzo's; an earlier "fix" was wrong, caught by the `ctxdump` real-ledger oracle. |
| `Regression_phase2_multi_mint_script_pairing` (`ledger-conway`) | Multi-policy mints ran the *wrong* Plutus script (redeemer index ignored). |
| `Regression_builtin_flat_tags` (`plutus-uplc`) | Builtin flat-wire tags were an *invented* scheme that diverged from canonical `DefaultFun` from tag 16 on — so real scripts decoded the wrong builtin. The textual conformance corpus (uses names, not tags) couldn't see it; only on-chain differential did. |
| `Regression_flat_debruijn_one_based_eval` (`plutus-uplc`) | de Bruijn indices must be 1-based end-to-end; a 0-based CEK lookup mis-resolved flat-decoded scripts — invisible to the named-variable corpus. |
| `Regression_empty_multiasset_output_value` / `Regression_preview_114551628_empty_multiasset_value` (`ledger-conway`) | A real Preview block (slot 114551628) carries `[coin,{}]`; bean's decoder must match the Haskell ledger's leniency or the follower wedges. |
| `Regression_min_fee_size_excludes_is_valid` (`ledger-conway`) | Min-fee size computation used the wrong 3-element CBOR shape (`is_valid` wrongly included) → +1 byte false-reject for aux-data txs. |
| `Regression_nesbcur_seed_block_count_drift` (`ledger-conway`) | Bootstrap seeded `nesBprev` but not `nesBcur` → per-pool block counts collapsed at the first boundary → rewards drift → sporadic leadership divergence epochs later. |
| `Regression_ns8_segwit_header_arm_offset` (`network-protocols`) | Era-wrapper header arm offset (the `ns8`/telescope-8 Conway index). |
| `Regression_chainsync_tip_deadlock` (`network-protocols`) | A ChainSync tip-handling deadlock. |
| `Regression_42_localtxsubmission_reject_hardfork` (`ledger-conway`) | Hard-fork rejection over LocalTxSubmission (N2C). |
| `Regression_cbor_indefinite_length_strings` (`cbor`) | Indefinite-length CBOR strings — a real on-chain encoding that crashed an earlier decoder. |

Full list: `git ls-files '**/regression/Regression_*.java'` (44 files across
`cbor`, `ledger-conway`, `network-protocols`, `node-app`, `plutus-uplc`,
`bean-wallet`).

---

## 2. Reality is the oracle — the strongest confidence story

The unit and property tests prove internal consistency. The tier that earns real
trust is the one where the expected value comes from *outside* bean — the
canonical implementation, the spec authors, or the live chain. A class of bugs
that are *invisible to bean's own tests* (e.g. the wrong-flat-tag and 0-based de
Bruijn bugs above) were caught *only* because an external oracle disagreed.

### A. UPLC conformance — 999/999 vs upstream IntersectMBO/plutus, value **and** budget

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/ConformanceTest.java`
- **Corpus:** `plutus-uplc/conformance/uplc/evaluation/` — **999** `.uplc`
  cases, vendored verbatim from upstream `IntersectMBO/plutus` at commit
  `252301cbb76fab8b764f26338e9c0682275b05a4` (Apache-2.0). Provenance:
  `plutus-uplc/conformance/README.md`.
- **What it proves:** bean's UPLC parser + de-Bruijn pass + CEK machine produce
  the *exact* result of every conformance case — and, crucially,
  `ConformanceTest.assertBudget(...)` asserts the computed **execution budget
  (CPU + memory)** against the vendored `*.uplc.budget.expected` goldens on every
  succeeding case (real variant-E cost model). Not just "right answer" but "right
  answer at the right cost."
- **Documented status (CLAUDE.md):** **100% — 999/999** across term (70),
  example (17), interleaving (18), builtin/constant (97), builtin/semantics
  (797). Re-run against fresh upstream: `make conformance-upstream`.

### B. On-chain script differential — real validators, the chain accepted them

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/OnChainScriptDifferentialTest.java`
  (+ `make onchain-diff`)
- **Oracle (twofold):** (1) the blockchain itself **accepted** each transaction,
  so the script must evaluate to success (never `error`); (2) the canonical
  `uplc` evaluator (and PluC, the C reference) independently reproduce the
  execution budget.
- **What it proves:** bean **decodes the real flat wire format** (4-bit type-tag
  list, chunked byte strings, filler alignment — its *own* `UplcFlatDecoder`) of
  real DEX/NFT/lending validators (tens of thousands of CEK steps, large `Data`)
  and evaluates them in agreement with the canonical evaluator.
- **Documented status (CLAUDE.md / memory):** `decodeFail=0`; **all 12
  formerly-divergent on-chain scripts are now byte-exact (result + CPU + memory)
  vs the canonical `uplc@252301c`**, built locally from the corpus commit. This
  is what surfaced the wrong-flat-tag and `mkNilData` bugs (regressions above).

### C. Ledger-state cross-check — bean's derived consensus state == the node's stored values

- **Test:** `ledger-conway/src/integrationTest/java/com/zw3rk/bean/ledger/conway/LedgerStateCrossCheckIT.java`
- **Oracle:** a **real Conway snapshot produced by cardano-node** — the node's
  own *stored* `nesPd` (pool distribution) and `nesRu` (reward update).
- **What it proves:** seed a `LedgerState` from the snapshot exactly as
  `FullNodeMain` does, then verify bean's **derived** values reproduce the
  ledger's stored ones: `poolDistributionForEpoch == nesPd` (leader-election
  distribution) and `computeRewardUpdate == nesRu` (epoch reward update). This is
  the whole 1b/1c stake + rewards engine, validated against the canonical node's
  arithmetic.
- **Documented status (memory):** **byte-exact vs nesRu, 3879/3879**.

### D. Differential vs PluC C reference — every corpus case + random terms

- **Tests:** `PluCDifferentialTest.java`, `UplcDifferentialProperties.java`
  (`make pluc-diff`, gated `-Dpluc.differential=true`).
- **What it proves:** every conformance case *and* jqwik-generated random terms
  evaluate identically (result + budget where variant-C≡E) on bean and the
  independent C evaluator. Random terms catch what fixed corpora cannot.

### E. CIP reference vectors — the spec authors as oracle

- **Test:** `plutus-uplc/src/test/java/com/zw3rk/bean/plutus/uplc/CipReferenceVectorsTest.java`
- **Oracle:** ~96 worked vectors **transcribed verbatim from the CIPs**
  (CIP-0121/0122/0123/0109 — integer↔bytestring, bitwise, shift/rotate,
  expMod). A *spec-author-sourced* oracle, deliberately independent of the
  implementation-derived conformance corpus, "so a shared upstream bug cannot
  hide." (Bonus: this very test found a CIP-0122 `readBit` documentation bug.)

### F. Live Preview / live-node integration (`src/integrationTest`, 41 ITs)

These talk to a **real relay / real chain** (run via `make test-integration
NETWORK=preview`). Highlights:

- `network-protocols/.../PreviewHandshakeIT`, `PreviewChainSyncIT`,
  `PreviewBlockFetchIT`, `PreviewBlockHashIT` — handshake, chain-sync,
  block-fetch, and block-hash agreement against a live Preview relay.
- `node-app/.../PreviewFollowIT`, `PreviewForwardValidationIT`,
  `PreviewWitnessIT` — follow the live tip and forward-validate real blocks.
- `node-app/.../OffHeapUtxoCrossCheckIT` — the off-heap UTxO store cross-checked
  against a node's `query-utxo` dump (the "oracle cross-check soak").
- `node-app/.../replay/{GenesisToShelleyReplayIT, MainnetByronUtxoReplayIT,
  MainnetByronWitnessIT, MultiEraReplayIT, MultiEraConservationIT,
  MultiEraWitnessIT, MultiEraNativeScriptIT, PreprodByronChainIT,
  PreprodGenesisVrfIT, PreviewGenesisVrfIT}` — replay real mainnet/preprod/preview
  history across eras and assert UTxO conservation, witnesses, native scripts,
  and VRF.
- `node-app/.../DevnetForgeAsPoolIT`, `DevnetKeyInteropIT`, `DevnetValidateIT`,
  `LeadershipScheduleIT` — the M3.5 cross-check: a **stock cardano-node adopts
  bean's forged blocks byte-for-byte** on a private Conway devnet.
- `ledger-conway/.../SnapshotLoaderIT`, `SnapshotUtxoIT` — load + serve a real
  Mithril Conway snapshot.

### G. The off-chain oracle soak (bean-index)

`bean-index/.../OracleCrossCheckTest.java` + `OracleCrossCheck.java` /
`OracleSoakMain.java` / `OracleUtxoJson.java`: bean's indexed UTxO is
continuously diff'd against a node's `query-utxo` dump (latest commit
`1eae7e00 feat(bean-index): oracle cross-check soak`).

### H. CDDL conformance — bean's wire bytes vs the ledger CDDL

- `network-protocols/.../HandshakeCddlConformanceTest.java`,
  `MiniProtocolCddlConformanceTest.java`,
  `ledger-conway/.../MaryValueCddlConformanceTest.java`: bean's encoders are
  checked against the Cardano CDDL / blueprint handshake vectors (oracle-grade
  per CLAUDE.md).

### I. Adversarial / fuzz (`tx-fuzzer`, negative tests)

- `tx-fuzzer` is a whole module for adversarial input: `ConwayTxFuzzer`,
  `AdversarialTx`, `N2cBlaster` blast a running node's N2C tx-submission with
  malformed txs (`make fuzz SOCKET=…`); `N2nConsumerFuzzTest`,
  `N2nProviderFuzzTest`, `MempoolFuzzProperties`, `N2cBlastIT` fuzz the N2N/N2C
  seams; `MempoolOracleTest` checks mempool admission against an oracle.
- `node-app/.../AdversarialFollowTest`, `plutus-uplc/.../AdversarialInputTest` —
  adversarial chain-follow and UPLC input.

---

## 3. The TDD gate and rule enforcement

The test discipline is **mechanical**, not aspirational. `make verify-rules`
runs every governance gate (and is part of the per-change Definition of Done):

```
verify-rules: license-check commit-check tech-debt-check docs-check \
              native-access-check dep-direction-check
```

| Gate | Script | Enforces |
|---|---|---|
| `license-check` | `scripts/check-license-headers.sh` | Apache-2.0 header on every source file (rule 14). |
| `commit-check` | `scripts/check-commit-trailers.sh` | No banned trailers (`Co-authored-by`, "Generated by", any AI/tool attribution) (rule 13). |
| `tech-debt-check` | `scripts/tech-debt-check.sh` | The 50-commit tech-debt ritual is current (rule 7). |
| `docs-check` | `scripts/lode-check.sh` etc. | `lode/` links + ADR numbering + frontmatter (rule 2). |
| `native-access-check` | `scripts/check-native-access.sh` | `--enable-native-access` (FFM downcalls) confined to sanctioned modules only — fails on native-access creep (ADR-0008). |
| `dep-direction-check` | `scripts/check-dependency-direction.sh` | Dependencies flow downward only; `ledger-conway` must **not** depend on the native `crypto-ffi-sodium` leaf (ADR-0009). |

**Test-pairing gate (rule 8):** `scripts/check-test-pairing.sh` (run by
`make lint`) verifies *every* production class has a matching
`Test`/`Properties`/`IT`/`NegativeTest`. It is warn-only by design — TDD writes
the test first, so this surfaces drift rather than blocking.

**TDD loop (rule 0):** `make test-watch [MODULE=<m>]` continuously re-runs tests
on change. The red→green sequencing is auditable in `git log` (the failing-test
commit precedes the fix commit).

---

## 4. Build & test tooling

All work runs inside the nix dev shell; the Makefile is the sole entrypoint.

| Target | What it runs |
|---|---|
| `make test [MODULE=<m>]` | Full suite (unit + property) via `gradle check`. |
| `make test-unit` | JUnit 5 unit tests only. |
| `make test-property` | jqwik property tests only. |
| `make test-integration NETWORK=<net>` | Integration tests vs a **live relay**. |
| `make test-watch` | Continuous re-run (the TDD loop). |
| `make conformance-upstream [SUBSET=…]` | Re-fetch the upstream plutus-conformance corpus and run `ConformanceTest`. |
| `make pluc-diff` | Differential the CEK vs the PluC C reference (corpus + random terms; result + budget). |
| `make onchain-diff [SAMPLE=N]` | Differential vs PluC/uplc on **real on-chain scripts**. |
| `make uplc-fuzz` | UPLC robustness/DoS invariants (`UplcFuzzProperties`). |
| `make fork-choice-diff` | Praos chain-order fork-choice differential. |
| `make fuzz SOCKET=<path>` | Blast a running node's N2C with adversarial txs. |
| `make lint` | shellcheck + nix fmt + **test-pairing** + script self-tests. |
| `make verify-rules` | All governance gates (see §3). |

The differential targets (`pluc-diff`, `onchain-diff`) are opt-in
(`-Dpluc.differential=true`) and gated on the PluC binary / corpus being present;
the conformance and integration targets `assumeTrue(...)`-skip when their
corpus/network is absent, so the default `make test` is hermetic.

---

## 5. Presentation-worthy test names

The 15 most evocative class / method names — each names a real, hard-won piece of
confidence. (From `git ls-files '*Test.java' '*IT.java'` and the regression list.)

1. `LedgerStateCrossCheckIT` — bean's derived consensus state == cardano-node's stored values.
2. `OffHeapUtxoCrossCheckIT` — off-heap UTxO vs a node's `query-utxo` dump.
3. `OnChainScriptDifferentialTest` — real on-chain validators, byte-exact vs canonical `uplc`.
4. `ConformanceTest` — 999/999 upstream Plutus conformance, value **and** budget.
5. `CipReferenceVectorsTest` — spec-author-sourced CIP vectors (found a CIP doc bug).
6. `DevnetForgeAsPoolIT` — a stock cardano-node adopts bean's forged blocks byte-for-byte.
7. `OracleCrossCheckTest` — the continuous index-vs-node UTxO soak.
8. `AdversarialFollowTest` — chain-follow under adversarial peers.
9. `AdversarialInputTest` — UPLC under adversarial input.
10. `HandshakeCddlConformanceTest` — bean's wire bytes vs the Cardano CDDL.
11. `MainnetByronWitnessIT` — replay + witness-check real mainnet Byron history.
12. `MultiEraConservationIT` — UTxO value conservation across every era.
13. `Regression_nonce_duplicate_block_double_fold` — the double-folded Praos nonce bug.
14. `Regression_builtin_flat_tags` — the invented-flat-tag bug only on-chain differential could see.
15. `Regression_flat_debruijn_one_based_eval` — the 0-based de Bruijn off-by-one invisible to the textual corpus.

Honourable mentions: `BlockCountSeedDriftIT`, `BeanSigmaDriftReplayIT`,
`ShardedParallelFoldEquivalenceTest`, `MultiEraReplayPathEquivalenceTest`,
`N2cBlastIT`, `PreviewForwardValidationIT`.

---

## 6. Confidence summary (one slide)

- **1967 test methods** (1945 `@Test` + 22 jqwik `@Property`), **44 frozen
  regressions**, across **17 modules** and three source sets (unit / property /
  live-integration).
- **Reality is the oracle** at the top tier: **999/999** UPLC conformance vs
  upstream Plutus (value + CPU + memory); **byte-exact** on-chain scripts vs the
  canonical `uplc`; ledger-state derivation **byte-exact vs cardano-node's
  stored nesPd/nesRu**; a **stock cardano-node adopts bean's blocks
  byte-for-byte**; and 41 live-network integration tests against real Preview /
  Preprod / mainnet history.
- **Mechanical discipline:** test-first (rule 0), positive+negative gate (rules
  4/8), regression-per-bug (rule 9), all enforced by `make verify-rules` +
  `make lint`'s test-pairing check.
- The suite was **not executed here** (needs nix + native libs; expensive); the
  green status above is the documented status in `CLAUDE.md` / project memory.
  Reproduce with `make test`, `make test-integration`, `make
  conformance-upstream`, `make pluc-diff`, `make onchain-diff`.


---


<!-- ===== SOURCE FILE: personality.md ===== -->

# The codebase has a personality

*Evidence pack for "Zero to One in Two Weeks". Every item cites a file path,
commit, or line. No private key material is reproduced. Repo:
`/Users/angerman/Projects/iohk/cardano-bean`.*

---

## 1. Most "I have become the spec" file

**Winner: `ledger-conway/.../MaryValueEncoder.java`** — a value re-encoder whose
entire reason to exist is to be *indistinguishable from the Haskell ledger*.

> *"The result is byte-for-byte what the node would produce."*
> — `MaryValueEncoder.java:39`

The class doc has fully internalised cardano-ledger's `Ord` instance, down to a
distinction most people never notice:

> *"that `Ord` is **pure lexicographic unsigned-byte order** — shorter-prefix-less,
> **not** CBOR length-first canonical order. We therefore sort with
> `Arrays.compareUnsigned` at both levels."*
> — `MaryValueEncoder.java` class Javadoc

It has stopped describing Java and started describing Haskell's `Data.Map`
serialization. It *is* the spec now.

**Runner-up:** `ledger-conway/.../ConwayTx.java` (1153 lines) — *"Verified against
conway.cddl"* with the CDDL grammar pasted inline as the source of truth
(`ConwayTx.java:40+`). The whole module's job is to consume block bytes
*"verbatim … so the forge can splice it into a block body byte-for-byte (no
re-encoding)"* (`ConwayTx.java:64`).

**Honourable mention — most "byte-for-byte" obsessed codebase:** the phrase
appears in **30+ source/test files** (`grep -rniE "byte-for-byte|byte-identical|
byte-exact"`). A sample: `ScriptDataBuilder.java:32` (*"Correctness is
byte-for-byte"*), `AncillaryManifest.java:42`, `MemPackTxOut.java:305`,
`ExMemory.java:26` (*"they must match byte-for-byte or the [budget diverges]"*).

---

## 2. Most "this is fine" workaround / leniency

**Winner: the empty-multiasset decode — "unwedge follower."** The Preview block at
slot **114551628** carries an output value `[coin, {}]` (an empty asset map). The
CDDL says that's malformed; the Haskell ledger accepts it as plain ada; therefore
it is on-chain; therefore bean *must* accept it or crash-loop forever behind the
tip.

The regression test narrates the incident
(`Regression_preview_114551628_empty_multiasset_value.java`):

> *"bean's `ConwayTx.decodeValue` threw 'output value with an empty multiasset is
> malformed', which wedged the node follower (it could not decode the block and
> crash-looped, frozen behind the tip)."*

The fix arc is two commits, TDD-ordered:
- `1c56ff72 ledger: failing test — empty-multiasset output value wedges block decode`
- `bb462b99 ledger: decode an empty-multiasset output value as ada (unwedge follower)`

The lesson, recorded as project memory: *"Loosen over-strict decode, don't assume
the chain is wrong."*

**The whole family of "this is fine" leniencies** (each one a block that would
otherwise wedge the follower):
- Non-canonical integers — `CborReader.java:31`, *"Decoding is lenient about
  minimal-length form … such encodings appear on-chain"*; regression
  `Regression_preprod_noncanonical_integer`.
- Indefinite-length **strings** — a live Preview block at slot **114401367**
  carries one; an earlier reject *"wedged the follower on that block"*
  (`CborReader.java` doc; `Regression_cbor_indefinite_length_strings`).

**Most philosophical "this is fine":** `GovernanceTracker.java:130-137` —

> *"a failure to decode the governance/delegation content of a single transaction
> is caught and skipped — it must never propagate out and stall the follow loop …
> The governance state feeds future enactment, **not block validity**, so a
> best-effort skip is safe and far preferable to wedging the follower on one
> surprising transaction (cf. the non-canonical integer that stalled the
> catch-up)."*

**Read this carefully — it is narrower than it sounds.** `GovernanceTracker` is a
`BlockSink` that keeps the *governance enactment state* (proposals / votes /
vote-delegation certs) current so the RATIFY/ENACT engine has live inputs. The "skip"
swallows a failure to decode a transaction's *governance content for that bookkeeping*
— it does **not** drop the transaction from ledger/UTxO validation or from state (that
is a separate path: `BlockValidator` / `LedgerValidator`). So this is best-effort
*governance-state* tracking that degrades gracefully, not the node ignoring a
transaction. (For the node's real enforcement posture — monitor vs enforce — see the
"Enforcement posture" note in `presentation_expose.md` §2 and `tests.md`.) The catch
block literally prints `"governance: skipping tx whose proposals/votes
failed to decode: "` and carries on. This is fine.

**Most institutionalised "this is fine":** an entire `--admission-mode
strict|lenient` flag (`FullNodeMain.java:195`, `:362`) where LENIENT means *"log
every non-accepted submission … invalid txs are logged, not dropped"* — a
"passive-sentry door" (`LocalNodeMain.java:40`).

---

## 3. Most elegant abstraction

**Sealed interfaces + exhaustive pattern-matching `switch`** — the project's
declared default for sum types (CLAUDE.md: *"Sealed interfaces model sum types …
never `instanceof` chains"*), and it actually delivers. `grep -rln "sealed
interface"` finds them used exactly where they should be — every mini-protocol's
message type is a sealed sum:

- `network-protocols/.../chainsync/ChainSyncMessage.java`
- `.../blockfetch/BlockFetchMessage.java`
- `.../txsubmission2/TxSubmission2Message.java`
- `.../handshake/HandshakeResult.java`
- `.../localstatequery/LocalStateQueryMessage.java`
- `bean-wallet/.../core/BuildResult.java`, `.../state/WalletAction.java`
- `bean-index/.../ingest/ChainEvent.java`, `.../Pattern.java`

A protocol state machine modelled as a sealed hierarchy decoded by an exhaustive
`switch` is the single cleanest "use the platform, don't transliterate Haskell"
win in the repo.

**Runner-up:** `Builtins.evaluateBuiltin` (`Builtins.java:62+`) — one giant
exhaustive `switch (builtin)` over the `BuiltinFunction` enum dispatching all 101
Plutus builtins. Ugly in size (see §5/§4), elegant in shape: the compiler proves
every builtin is handled.

---

## 4. Most terrifying abstraction

**Winner: `consensus/.../FixedPoint.java` + `NonIntegral.java`** — a hand-built
34-digit fixed-point arithmetic substrate whose only purpose is to reproduce
Haskell's `Data.Fixed` rounding *exactly*, so the Praos leader check agrees with
the ledger **bit-for-bit in the razor-thin boundary band**.

> *"`Data.Fixed` rounds **toward negative infinity** (Haskell `div`) … so
> `floorDiv` is used throughout — **never** `BigInteger.divide`, which truncates
> toward zero."*
> — `FixedPoint.java` class Javadoc

> *"natural log via a continued fraction … and the early-exiting Taylor comparison
> of `e^x` … it must match the reference's algorithm and rounding exactly
> (review M-5). Recursion in the Haskell source is rendered as bounded loops
> here."*
> — `NonIntegral.java` class Javadoc

What makes it terrifying is the stakes-to-subtlety ratio: a single
truncate-vs-floor mistake on a value like `ln(1 − f)` (which is negative, so the
rounding *direction* matters) silently makes you elect — or fail to elect — a
slot leader differently from the rest of the network. The horror is documented
calmly, which is somehow worse.

**Runner-up:** `crypto/.../Sum6Kes.java` — a sealed-interface implementation of
the `Sum6KES Ed25519 Blake2b_256` Merkle-tree key-evolving signature scheme. Per
CLAUDE.md's crypto policy this is *"our composition"* of a *"documented MMM scheme
— not a primitive"* — i.e. the one place the rule-10 "never roll your own crypto"
line is walked right up to, deliberately, with a citation.

---

## 5. Most boring-looking file that did heroic work

**Winner: `cbor/.../CborReader.java`** (543 lines). It looks like the most boring
file in any codebase — a CBOR decoder, a solved problem since RFC 8949. Its
Javadoc reveals it is load-bearing for the *entire node's survival on the live
chain*:

> *"a chain-following decoder must accept what `cborg` produces … an earlier reject
> of indefinite-length strings, audit item CBOR-5, wedged the follower on that
> block."*
> — `CborReader.java:26-44`

It is "streaming, zero-copy … over a MemorySegment … the same reader serves wire
decoding and on-disk reads" — and every leniency it grew (§2) was paid for by a
real block at a specific slot that briefly took the node offline. The most boring
file is the one that has been bitten the most.

**Runner-up:** `MemPackTxOut.java` — a TxOut codec whose comment at line 305
notes that getting the integer encoder wrong meant *"diverging byte-for-byte from
the node"* on `query utxo`; regression `Regression_mempack_txout_bignum_uint64`.

---

## 6. Most useful / most emotionally-loaded log line

**Most emotionally-loaded:** `BlockValidator.java:242` —

```
"⚠ block phase-2 divergence at slot "
```

This is the line that prints when bean's Plutus evaluator disagrees with a block
the network already accepted as valid. Every occurrence is a small existential
crisis ("the chain says yes, I say no — who's wrong?"), and it is precisely the
line that keeps phase-2 enforcement in monitor mode (roadmap §9.2). Its siblings:
`"⚠ block phase-1 divergence at slot "` (`:288`) and the doom-line
`"adopted block fails phase-1 at slot "` (`:298`).

**Most quietly triumphant:** `BlockValidator.java:264` — `"✓ GOV agree"` vs
`"⚠ GOV diverge"` on the same line. A binary verdict on whether bean's governance
rules match reality, every block.

**Most useful (operationally):** `HeaderMonitor.java:450` —

```
"[hdrmon] NONCE-VERIFY at slot %d vs %s (per-block η evolution vs the node):"
```

This is the diagnostic that cracked the cross-boundary nonce saga: per-block η
evolution compared against the oracle node, slot by slot.

**Best emoji-driven UX:** `LeadershipScheduleEmitter.java:108` — `"📅 epoch %d:
%s (%s…) σ=0 → 0 leader slots"` — a calendar emoji telling you, gently, that your
pool has no stake and will never lead.

---

## 7. Most optimistic commit message

**Winner:** `24f45670 consensus: from-genesis TPraos VRF verification — η₀
cracked (M8.2)`. "**η₀ cracked**" is the sound of someone who has just defeated
the Shelley genesis nonce after a long fight. (Project memory corroborates: *"the
'VRF puzzle' was leadership, not the VRF."*)

**Strong contenders:**
- `3a28e072 node: trustless from-genesis N2N sync orchestrator — works live` —
  the two most optimistic words in systems programming: *works live*.
- `796b8607 sync: overlap pipeline + batch fsync — 62 -> 327 blk/s from-genesis`
  — a 5× number in a single subject line.
- `1a6adbb7 docs: record the 3.48x full from-genesis validation (37.5 min, 0
  violations)` — *0 violations* is the whole job, stated as an aside.
- `d75366e6 sync: self-healing header stream — reconnect + re-intersect on drop`
  and `28b709d6 …self-healing fetch worker pool` — "self-healing" twice in one
  day is peak optimism.

**Most honest anti-optimism (for contrast):** `a635a54d sync: revert low-RTT
header probe — it hung startup for minutes`. The same `/goal` energy, pointed at
its own mistake.

---

## 8. Most heroic test name

`git ls-files '*Test.java' '*IT.java'` + `Regression_*`. The hall of fame:

- **`DevnetForgeAsPoolIT`** — the M3.5 gate as a test: forge a block as a
  registered pool and prove a stock node would adopt it. The doc
  (`DevnetForgeAsPoolIT.java:38`): *"our validator agrees with a stock node
  byte-for-byte."*
- **`Regression_nonce_duplicate_block_double_fold`** — names the exact bug
  (re-delivered blocks double-counted into the evolving nonce) in the filename.
- **`BeanSigmaDriftReplayIT`** — replays the real on-chain chain to hunt a
  drifting σ; its log lines are tagged `[σ-drift]` throughout
  (`BeanSigmaDriftReplayIT.java:137+`).
- **`N2nProviderFuzzTest` / `N2nConsumerFuzzTest` / `AdversarialFollowTest` /
  `AdversarialInputTest`** — the "assume the peer is hostile" suite.
- **`Regression_value_conservation_coin_overflow`** — Javadoc: the check is
  *"latent while phase-1 was monitor-mode; load-bearing once [enforced] on
  adversarial network input."*
- **`PreprodGenesisVrfIT`** — `:99`: *"VRF must verify from the preprod Shelley
  η₀."*

The naming convention itself is heroic: `Regression_<slug>` files read as a
catalogue of *every way the real chain has surprised a fresh node* —
`empty_multiasset`, `noncanonical_integer`, `ns8_segwit_header_arm_offset`,
`peersharing_ipv4_octet_order`, `babbage_collateral_balance_ada_only`.

---

## 9. Notable comments that link code → `lode/` research (the discipline)

The "code comments link to spec, `lode/` links to source + upstream spec"
discipline (rule 2) is visibly enforced. Examples where a source comment cites a
specific research doc:

- `CborReader.java:34` → `lode/research/cbor/non-canonical-integer-leniency.md`
- `ExMemory.java:26` → `resources/cost-model/README.md` (the cost-model goldens)
- `UplcFlatDecoder.java:156` — explains a decode-leniency *divergence* inline.
- `Regression_preprod_noncanonical_integer.java:34` →
  `lode/research/cbor/non-canonical-integer-leniency.md`
- The consensus comparator is grounded in `lode/research/consensus/REVIEW.md`,
  whose flag *"The `Down` inversion is load-bearing and counterintuitive"*
  (REVIEW.md:25) is the kind of note that prevents silently following minority
  forks.

---

## 10. The funniest / most quotable lines — the absurdity of "build a Cardano node in Java in two weeks"

1. **The whole CLAUDE.md crypto policy table** is a deadpan list of "things we
   swore we would never write" right next to "things we wrote anyway, carefully":
   *"We **never** implement a cryptographic primitive"* … followed by KES
   (*"our composition … not a primitive"*) and BLS12-381 (*"Replaced an earlier
   hand-rolled pure-Java tower-field implementation — a rule-10 violation that
   could not match IETF hash-to-curve or the optimal-ate pairing."*) — a confession
   that they did, briefly, roll their own pairing-friendly curve, and it didn't go
   well. (`CLAUDE.md`, Crypto policy.)

2. **CLAUDE.md, on Byron:** *"we … never implement Byron or other legacy eras."*
   Reality: the `ledger-byron` module exists, with `00abe57d ledger-byron: Byron
   OBFT block-signature verification` and ADR-0018 (*"sync from genesis — full
   historical validation"*). Two weeks was enough time to break your own promise
   about scope.

3. **`a635a54d sync: revert low-RTT header probe — it hung startup for minutes`**
   — the one-line tragedy of a clever optimisation.

4. **`NonIntegral.java`:** *"Recursion in the Haskell source is rendered as
   bounded loops here."* — the entire "idiomatic Java, don't transliterate
   Haskell" philosophy compressed into nine words, while doing exactly that to a
   Taylor series.

5. **`MaryValueEncoder.java:39`:** *"The result is byte-for-byte what the node
   would produce."* — the project's mission statement, hiding in a comment about
   sorting asset names.

6. **`GovernanceTracker.java:136`** (full quote in §2): catching *"one surprising
   transaction"* and skipping it rather than wedging — "surprising transaction"
   being the politest possible name for "a block on the live chain that broke our
   assumptions again."

7. **The σ / η notation everywhere.** Commit subjects and log tags casually use
   `σ-drift` (`d0658f1a`, `10a41540`), `η₀ cracked` (`24f45670`), `σ=0 → 0 leader
   slots` (`LeadershipScheduleEmitter.java:108`). The codebase speaks fluent Greek
   because the Praos paper does.

8. **`roadmap.md` opening:** *"⚠ STALE — read §9 first."* A roadmap that warns you
   it has already outrun itself — because at ~85 commits/day, it had.

---

## UNKNOWN / not investigated

- Whether any single comment explicitly jokes about the "two weeks" framing in
  prose — searched (`grep -rniE "two weeks|from scratch|half of cardano"` in
  `*.java`) and found **no** in-source two-weeks joke; the absurdity lives in the
  commit log and CLAUDE.md, not in code comments. Marked UNKNOWN for any
  in-source explicit time-frame humour.


---

