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
