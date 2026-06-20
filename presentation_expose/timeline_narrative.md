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
