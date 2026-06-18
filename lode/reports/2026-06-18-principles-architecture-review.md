---
type: Report
title: "Principles & architecture review — SOLID/CLEAN + the 4 core principles"
---

# Principles & architecture review — SOLID/CLEAN + the 4 core principles

**Date:** 2026-06-18
**Master at writing:** `26b878dc`
**Scope:** A whole-codebase review (360 main Java files, ~65k LOC across 15 Gradle
modules) against SOLID, CLEAN, and the project's four core design principles, grounded
in source with `file:line` evidence and with **every finding independently re-verified
at source** before it was counted.

The four core principles (the governing lens):

- **P1 — Event-driven where sensible** (for performance). Polling / busy-wait /
  fixed-sleep loops are smells unless genuinely required (keep-alives, timeouts,
  backoff). The just-landed removal of the 50 ms ChainSync tip-poll (`26b878dc`) is
  the bar.
- **P2 — Prefer immutable static data over mutable dynamic data.** Records, `final`
  fields, value types; no non-`final` mutable `static`; `Optional` over `null`;
  `byte[]` fields in records defensively copied in the compact constructor.
- **P3 — Prefer functional style over imperative/iterative** for readability. Sealed
  interfaces + exhaustive pattern-matching `switch` over `instanceof`-chains and
  integer-tag if/else; transformations over index loops; side-effect-free methods.
- **P4 — Prefer clean combinator libraries and clean functionality boundaries.**
  Composable codecs/parsers; SRP; DIP; strictly-downward module dependency flow;
  no god-classes; files `<~1000` LOC.

---

## Method

A deterministic multi-agent workflow (`find → adversarially-verify → synthesize`),
143 agents total:

1. **Review (21 reviewers).** 17 module slices (big modules split by concern) + 4
   cross-cutting principle sweeps (P1 polling, P2 mutable-state, P3 functional, P4
   boundaries). Each reviewer read real files, cited `file:line`, and pasted the
   actual code; each was told that high-perf deviations are often **deliberate and
   documented** (KES key evolution, mempool, off-heap buffers, hot loops) and to check
   CLAUDE.md + `lode/decisions/*.md` before flagging.
2. **Verify.** Every finding was handed to an independent skeptic instructed to
   **refute it unless the source clearly supported it** — re-read the cited lines,
   confirm the snippet matches, and judge whether it is a real violation or a
   justified/documented design. One verifier *executed* the project's own
   `scripts/check-dependency-direction.sh` gate to settle a disputed claim.
3. **Synthesize.** Confirmed/partial findings retained with verdicts; refuted ones
   recorded separately; conflicts reconciled against the authoritative evidence.

**Tally:** 122 raised → **115 survived verification** (84 confirmed + 31 partial),
**7 refuted**, **84 strengths** recorded. Severity after verification:
**1 high · 31 medium · 83 low**. By principle: P4 boundaries 45 · P2 immutability 32 ·
P3 functional 16 · CLEAN 13 · P1 event-driven 8.

---

## Verdict

This is a **high-quality, principle-aligned codebase.** The prevailing patterns are
exactly the intended ones — sealed + exhaustive `switch`, immutable records,
event-driven virtual-thread loops, clean downward module flow — backed by 84 recorded
strengths and only **one** high-severity finding. The genuine issues cluster into a
small number of **systematic, mostly mechanical** themes. Notably, the single most
common violation (the `byte[]` defensive-copy rule) is the project's *own* documented
rule, applied consistently in the network layer and missed in a cluster of ledger/crypto
records — an inconsistency to close, not a design dispute.

---

## Strengths (grounded)

- **P3 — sealed + pattern-matching is the norm.** Every N2N message family
  (`ChainSyncMessage`, `BlockFetchMessage`, `HandshakeResult`) is a sealed interface of
  immutable records; drivers dispatch with exhaustive `switch`; int-tag dispatch is
  confined to the CBOR boundary in the codecs. `CekMachine` is a genuinely functional
  evaluator: sealed `Term`/`Const`, an immutable cons-list environment, immutable
  value/frame/state records, evaluation driven by one exhaustive switch on state.
- **P4 — clean combinator layers.** `FixedPoint`/`NonIntegral` (consensus exact-math)
  and the `CostingFun`/`BuiltinCostModel`/`CostModel` trio (plutus) are textbook small,
  immutable, data-driven combinator designs. The **Era registry** is an exemplary new
  boundary — one immutable enum as the single source of truth for era wire identity,
  replacing scattered magic constants. `MuxBearer` is a clean transport abstraction;
  the wallet's `GraphLayout` is a pure, JavaFX-free, unit-tested geometry engine the
  view only renders.
- **P1 — overwhelmingly event-driven.** `ChainDb.awaitTipChange` (a `notifyAll`/`wait`
  tip-change primitive) drives the N2N `ChainSyncServer` + `ChainDbChainReader` with
  zero poll latency; mux loops are blocking `Condition`-awaits; the forge loop sleeps
  precisely to the next slot boundary.
- **P2 — strong discipline.** The mutable-state sweep found **zero non-`final` mutable
  static fields** across the whole tree. The genuinely mutable subsystems (`Mempool`,
  `LedgerState`, `SnapshotUtxo`, `LiveMetrics`) each carry an explicit, accurate
  synchronization-contract Javadoc matching CLAUDE.md's sanctioned-exception policy.
  `RawUtxoStore` + `ImmutableDb` realised the ADR-0006/0010 off-heap goals cleanly.

---

## HIGH (1)

### `CekMachine` has two evaluators kept in lock-step by hand — and they have already drifted

- **Principle:** P3 (DRY) / SRP / OCP
- **Location:** `plutus-uplc/src/main/java/com/zw3rk/bean/plutus/uplc/CekMachine.java:749-818`

`stepComputing` (781-818) re-implements the 10-case Computing branch of the main
`evaluate()` loop (289-342); `forceToConst` (749-779) re-implements the
Returning/Halted/Error driver loop. There are now two steppers that must be kept
byte-for-byte identical by hand.

**Verification (confirmed, high):** the drift has already begun — the duplicate emits
`"Unbound variable at "` vs the main loop's `"...at de Bruijn index"`, and `"error
term"` vs `"Encountered error term"`. A **stronger latent issue** was found beyond the
reviewer's claim: the main loop charges `costModel.addTermCost(t)` on every Computing
step and threads `costModel` into `handleReturn`, but `stepComputing` takes **no
`CostModel` and charges nothing**, and `forceToConst` passes `null` to `handleReturn` —
so the entire forced sub-evaluation (used by `chooseUnit`/`chooseList`/`chooseData` and
the generic `constArgs` path) runs **uncharged in a consensus-critical phase-2 budget
evaluator**. No ADR or comment sanctions this.

**Fix:** make `evaluate(term, env, cost)` the only stepper (it already accepts an
arbitrary `initialEnv` and a nullable `CostModel`); implement `forceToConst` by running
that loop with a `Force` frame pre-pushed, then delete `stepComputing`. One dispatch
table, no drift, no uncharged path.

---

## MEDIUM (31), grouped by theme

> Where two reviewers (a module slice and a cross-cutting sweep) independently flagged
> the same site, the entries are merged below and the independent corroboration noted.

### Theme 1 — P2: the `byte[]` defensive-copy rule, on consensus/security-critical records

The network layer applies the rule consistently (`Point`, `ChainSyncMessage.RollForward`,
`BlockFetchMessage.Block` all `clone()`); the ledger/crypto layer has a cluster of
outliers where the arrays demonstrably escape to callers. All are latent (arrays are
currently consumed read-only) but mechanical to fix; the inconsistency itself is the smell.

- **`RawTx`** — `ledger-conway/.../RawTx.java:25`. The record has no compact constructor;
  all three raw-CBOR arrays are stored/returned by reference and are spliced verbatim
  into block bodies by `BlockForge.body()`. *Confirmed.*
- **`WitnessSet` nested records** — `ledger-conway/.../WitnessSet.java:72-111`.
  `VkeyWitness`, `NativeScriptWitness`, `PlutusScript`, `Redeemer` byte[] (and the outer
  `List<byte[]> plutusDatums`) are uncopied; these feed `Ed25519.verify` and the
  Blake2b-224 script-hash credential match in `Phase2Validator`/`LedgerValidator`.
  *Confirmed; security-relevant.*
- **`UtxoEntry.referenceScriptHash`** — `ledger-conway/.../UtxoEntry.java:111-128`.
  Stored by reference with no accessor warning; siblings `AssetId`/`Credential`/`Cert`
  all clone. `Transaction.Output` shares the same omission. *Confirmed.*
- **`TxSubmission2` messages/provider** — `network-protocols/.../txsubmission2/TxSubmission2Message.java:56-68`
  + `TxProvider.java:34`. `TxIdAndSize.txId`, `RequestTxs`/`ReplyTxs` `List<byte[]>`,
  `Entry(byte[] txId, byte[] tx)` uncopied — the only N2C-adjacent records that skip the
  copy every other one performs; the arrays flow into the mempool. *Confirmed.*
- **VRF `KeyPair` secret key** — `crypto-ffi-sodium/.../SodiumVrf.java:121-122`. The
  record hands out the live 64-byte VRF **secret-key** array; `OperationalCert` next door
  clones, and `Sum6Kes.SignKey` documents its deliberate no-copy contract — `KeyPair`
  does neither. *Confirmed; most sensitive field in the slice.*

### Theme 2 — P1: residual polling, all rooted in one missing abstraction

`Mempool` is fully `synchronized` but exposes **no change-signal** (`notifyAll`/`await`),
so the protocol layer has nothing to block on and must poll. `ChainDb.awaitTipChange`
is the proven analogue that already eliminated the chain poll.

- **`LocalChainSyncServer` 50 ms tip-poll** — `network-protocols/.../localchainsync/LocalChainSyncServer.java:114-129`
  (`TIP_POLL_MILLIS=50`, line 43). *The exact pattern just removed from N2N, re-appearing
  on the N2C path.* The sibling `ChainSyncServer.awaitNextHeader` (121-129) already solves
  it via `ChainReader.awaitNextHeader`, and the event-driven `ChainDbChainReader` override
  is wired to this same reader instance in production (`FullNodeMain:210/401`). One-line
  fix. *Confirmed; independently flagged by the `net-proto-b` and `xc-event-driven`
  reviewers. Commit `26b878dc` ("drop the 50ms tip poll") demonstrably did **not** touch
  this file.*
- **`LocalNodeMain` 250 ms reporting poll** — `node-app/.../localclient/LocalNodeMain.java:79-86`.
  Re-snapshots `mempool.txIds()` (a `synchronized`, O(n) scan) 4×/s purely to print
  "admitted tx" lines, contending the mux protocol lock. *Confirmed.*
- **`TxSubmission2Client` 200 ms mempool poll** — `network-protocols/.../txsubmission2/TxSubmission2Client.java:166-178`
  (`MEMPOOL_POLL_MILLIS=200`). Holding a blocking `RequestTxIds` open is protocol-correct,
  but the wait is a poll → a locally-submitted tx waits up to 200 ms before N2N diffusion.
  *Confirmed.*

**One fix clears all three:** add `Mempool.awaitChange(version, timeout)` (bump a version
under the existing `synchronized` add/admit, `notifyAll` waiters), expose it through
`TxProvider`, and have all three sites block on it.

### Theme 3 — P4: duplication that wants a shared combinator

- **Chain-sync state machine duplicated** — `network-protocols/.../localchainsync/LocalChainSyncServer.java:74-103`
  vs `chainsync/ChainSyncServer.java`. Near-verbatim `run()`/`handleIntersect()`/cursor
  logic; `ChainSyncServer` carries an explicit `TODO(S18)` to extract it. The duplication
  is *where* the 50 ms poll regressed (Theme 2). *Confirmed.*
- **Three multi-asset "regroup flat→nested + emit CBOR" implementations** —
  `ledger-conway/.../MemPackTxOut.java:268-277`, `MaryValueEncoder.encodeMultiAsset`,
  `ScriptDataBuilder.value`, with **three different key orderings by design** (CBOR
  canonical vs Haskell `Ord` vs Plutus consensus order). Dangerous precisely because a
  maintainer can't tell which must change together. Extract
  `MultiAsset.grouped(Comparator)`. *Confirmed.*
- **`ScriptDataBuilder.value` is O(n²)** — `ledger-conway/.../ScriptDataBuilder.java:150-168`.
  Discovers distinct policies with `stream().noneMatch` (O(P²) `Arrays.equals`) then
  re-scans the whole keySet per policy (O(P·E)) on the phase-2 path, where the two sibling
  encoders do the same grouping in one O(E log E) `TreeMap` pass. *Confirmed (real
  multi-asset values are small, so practical blowup is bounded).*
- **Byron hand-rolls CBOR primitives** — `ledger-byron/.../ByronWitness.java:116-149`
  (also `ByronObft`, `ByronGenesisUtxo`). Private `cborUInt`/`cborByteString`/`concat`
  reimplement what `CborWriter` provides (and what sibling `ByronAddress.encode` uses) —
  explicitly *cold* paths, so no perf justification, and the copies have already drifted
  (u32 vs u64). *Confirmed.*
- **`Builtins` length-decode copy-paste** — `plutus-uplc/.../Builtins.java:1448-1465`.
  The CBOR header/length unroll is duplicated across 5+ codec methods with subtly
  different bounds guards and cursor advancement — a real off-by-one risk in a
  consensus-critical Data decoder; consolidation helpers (`readCborLength`,
  `determinePosLen`) already exist but are bypassed (`determinePosLen` is dead). *Confirmed.*
- **`UplcParser` data-constructor parsing triplicated** —
  `plutus-uplc/.../UplcParser.java:1079-1201`. `parseDataValue`/`parseMapEntryValue`/
  `parseDataConstructor` are ~230 lines of overlapping switches with **divergent supported
  subsets** (the third handles only I/B/Constr) — the same class as the historical
  Data/flat-decode bugs. Contributes to the file's 1411 LOC. *Confirmed.*
- **`HeaderMonitor` re-parses the header** — `node-app/.../HeaderMonitor.java:243-276`.
  Hand-decodes the 10-field Conway `header_body` (slot/prevHash/issuer/vrf/opcert/version)
  that `BlockHeader` already decoded and that the caller holds in hand — duplicate layout
  knowledge in two parsers that must stay byte-aligned. *Confirmed.*
- **Force-count knowledge split + dead stub** — `plutus-uplc/.../UplcAst.java:408-410`.
  `BuiltinFunction.forceCount()` unconditionally returns `0` (comment implies it should
  vary) with **zero callers**, while the real per-builtin force requirement lives in
  `CekMachine.requiredForceCount` (729-747). A trap: a contributor wiring up the enum
  method gets silently-wrong force handling. *Confirmed; independently flagged by the
  `uplc-builtins` and `uplc-cek` reviewers.*

### Theme 4 — P4 / SRP: god-files & methods

- **`FullNodeMain.main` is a ~660-line composition god-method** —
  `node-app/.../FullNodeMain.java:101-761`. Serially owns arg parsing, network/db
  resolution, Mithril snapshot verify, off-heap freshness logic, overlay-resume alignment,
  mempool upgrade, validator/monitor wiring, governance decode+enactor, ledger-state
  seeding, peer-governor wiring, producer startup, an inline virtual-thread leadership-ical
  loop, and follow dispatch. Helpers exist (`composeFollowSink`, `startBlockProducer`)
  showing the right factoring; decompose into a `NodeConfig` record + `loadSnapshotBundle`
  + `wireValidationAndGovernance` steps. *Confirmed; mitigated by being run-once startup
  with thorough comments.*
- **`UtxoGraphView` god-class (1098 LOC)** — `bean-wallet/.../ui/UtxoGraphView.java:98-154`.
  Render + gesture state + **coin-control build/sign/submit** + network I/O over a Unix
  socket. The project's own tech-debt sweep flags the same file and recommends the same
  `CoinControlSend`/`WalletSubmitter` extraction. *Confirmed.*
- **`SnapshotUtxo` (653 LOC) carries five responsibilities** —
  `node-app/.../localclient/SnapshotUtxo.java:69`. Serve + apply blocks + persist + CBOR
  codec + off-heap scan. Extract an `OverlayCheckpoint` (persistence) and a `UtxoCodec`.
  *Confirmed (listed low by the slice reviewer; corroborates the SRP theme).*
- **Split package across the module boundary** — `crypto-ffi-sodium/.../Bls12381.java:17`.
  `Bls12381` and `SchnorrBip340Native` declare `package com.zw3rk.bean.crypto` — the
  *pure* `crypto` module's package — while the same native module correctly isolates
  `SodiumVrf`/`SodiumEd25519` under `.sodium`. Undercuts ADR-0008's "native lives only in
  the `.sodium` leaf" signal and blocks future JPMS `module-info`. (Confinement is still
  enforced at the build level, hence medium.) *Confirmed.*

### Theme 5 — P3: null/sentinel returns & `instanceof` ladders over sealed types

- **Wallet send pipeline returns bare `null`** — `bean-wallet/.../core/CoinSelector.java:61-85`
  and `TransactionBuilder.java:43-104`. `largestFirst` and `build`/`buildExplicit` collapse
  distinct outcomes (insufficient funds vs **fee non-convergence** vs dust) into one untyped
  `null`; the UI (`SendPanel`) then mislabels fee-non-convergence as "insufficient funds."
  These are cold, user-facing computations where CLAUDE.md's "use `Optional`/sealed result"
  applies. *Confirmed; independently flagged by the `bean-wallet` and `xc-functional`
  reviewers. Suggested: `sealed BuildResult { Built | InsufficientFunds | DustChange |
  FeeDidNotConverge }`.*
- **Derivation path as `int[]{role,index}` with an `int[]{-1,-1}` sentinel** —
  `bean-wallet/.../core/HdWallet.java:102-112`. A tuple-as-array tagged-union that `Signer`
  defensively unpacks in two places (with subtly different fallbacks). CLAUDE.md explicitly
  bans transliterated manual tagged unions. Suggested: `record DerivationPath(int role,
  int index)` + `Optional`. *Confirmed (no live mis-signing bug; -1 can't collide).*
- **Dead `txOutSize` field on the central wallet `Utxo` record** —
  `bean-wallet/.../core/CoinSelector.java:32-50`. Part of the record and weighed in
  `equals`/`hashCode`, but never read (every site passes the magic literal `60`); fees are
  sized from hard-coded constants. Immutable *dead* data. *Confirmed.*
- **Era/protocol dispatch via magic `blockArm` integers** —
  `consensus/.../GenesisVrfReplay.java:100-148`. `tpraos = arm <= 5`, `window = arm <= 6
  ? ... : ...` re-introduce the magic numbers the Era registry / `ConsensusProtocol.forEra`
  were built to remove (and are non-exhaustive: a new era silently falls into the Conway
  branch with no compile-time decision). *Confirmed (correct today; exhaustiveness hazard).*

### Theme 6 — correctness-adjacent

- **`MemPackTxOut` hand-rolled bignum — a latent encoding bug** —
  `ledger-conway/.../MemPackTxOut.java:285-292`. Threshold is `amount > Long.MAX_VALUE`, so
  native-asset quantities in `(2^63-1, 2^64-1]` are emitted as a tag-2 bignum instead of a
  plain uint64 — **byte-divergent from the node** on a legal output; and `toByteArray()`'s
  sign byte isn't stripped. This is the on-the-wire Conway `TxOut` served over N2C LSQ.
  Fix: `w.writeInteger(amount)` (the canonical combinator `MaryValueEncoder` already uses).
  Untested above 2^63-1. *Confirmed (legal-but-rare trigger).*
- **Snapshot UTxO loaders drop the reference script** —
  `ledger-conway/.../SnapshotLoader.java:868-889` (and `LedgerSnapshot.java:125`'s 3-arg
  ctor). The MemPack decoder resolves only coin + payment credential, so
  `referenceScript`/`referenceScriptHash`/inline-datum are always null for pre-snapshot
  outputs, while the live `ConwayTx` block path populates them → behaviour differs by
  provenance. This is the known TX-10 / phase-2 "no Plutus script found" gap. *Confirmed
  (currently monitor-mode).*
- **`MmappedUtxo` couples `storage` to `ledger-conway`** —
  `storage/.../MmappedUtxo.java:19-22`. The *sole* file under `storage/src/main` importing
  `ledger.conway`, and the sole reason `storage/build.gradle.kts` carries
  `implementation(project(":ledger-conway"))`. ADR-0010 designed `RawUtxoStore` specifically
  to make `storage` a clean leaf; `MmappedUtxo` is lossy, gated off by default
  (`-Dcardano.bean.experimental.mmapUtxo`), and slated for retirement (STOR-9).
  **See the reconciliation below — this is a coupling/cleanup item, *not* a
  dependency-direction violation.** *Confirmed (coupling); direction-claim refuted.*
- **`MmappedUtxo.countEntries` relies on an all-zero end-of-map sentinel** —
  `storage/.../MmappedUtxo.java:57-62`. Scans until the first record with `txId[0]==0 &&
  index==0`; a legitimate UTxO whose blake2b txId starts with `0x00` at index 0 (~1/256)
  would be read as the sentinel, silently truncating the store. `RawUtxoStore` stores an
  explicit header count. *Confirmed (off by default; retire the class).*
- **Mux egress: per-SDU dual-syscall flush under the global lock** —
  `network-mux/.../Mux.java:271-287`. Each SDU issues two `bearer.writeFully` calls
  (header, payload), each an unbuffered `write` + `flush` on the raw socket stream, all
  while holding `egressLock` (which also blocks keep-alives/ChainSync replies). A large
  BlockFetch reply splits into ~1900 SDUs → thousands of syscalls. The lock is justified
  for SDU interleaving; the per-SDU flush is not — coalesce into one `write`+`flush` per
  `writeSdu` (or wrap in `BufferedOutputStream`). *Confirmed.*

---

## Reconciliation — a conflict the verification caught

Two reviewers (and one verifier) claimed `storage → ledger-conway` is an **"upward
dependency violating downward flow."** The `xc-boundaries` verifier **actually ran
`scripts/check-dependency-direction.sh` (exit 0)** and found the project's enforced rank
table places `storage` (rank 4) *above* `ledger-conway` (rank 3) — so that edge is a
**legal downward dependency**. The direction claim is therefore a **false positive** (one
verifier let a softened version through without running the gate; the gate is authoritative).

**What is real and survives:** `MmappedUtxo` is the sole reason `storage` depends on
`ledger-conway` at all; ADR-0010 designed `RawUtxoStore` to make `storage` a clean leaf;
the replacement already exists and is used in production; `MmappedUtxo` is owner-gated
retirement debt (STOR-9) with a fragile `countEntries` sentinel. So this is **coupling
cleanup + a robustness flaw**, not an architecture violation.

Separately, **`ledger-api` is a vestigial DIP seam** — no module depends on it and its
only type (`BootstrapMode`) is unused by the node, so the advertised abstraction boundary
does not exist yet. Either make it load-bearing (have `ledger-conway` implement an
`EraCodec`/`LedgerRules` interface and `node-app` consume it) or scope its doc down to
"placeholder."

---

## What verification threw out (7 refuted)

These were raised but **refuted** at source — recorded so they are not re-litigated:

1. **`BlockFetchClient.collectBatch` "double-clones" the block** (`blockfetch/BlockFetchClient.java:90`)
   — false positive: misread Java record semantics; a compact-constructor clone copies once
   at construction, accessors don't clone. No extra cost.
2. **`VolatileDb` is "stale dead-weight"** (`storage/VolatileDb.java:27`) — not dead (used by
   `--once`, `followOnce`, two test sets); the only kernel of truth is a misleading *name*
   and minor positional-IO DRY with `ImmutableDb`.
3. **`FixedPoint` recursive `ipow`/`lncf` "unbounded stack recursion"** (`consensus/FixedPoint.java:108`)
   — bounded O(log n) ≤ ~128 frames, a faithful port; an iterative loop is cosmetic, not a
   robustness fix.
4. **`ConwayTx.decodeBody` "boxed single-element arrays fight functional style"** (`ConwayTx.java:261`)
   — sanctioned decode-boundary idiom; the support argument cited methods in a *different*
   file (`ScriptContextBuilder`), and CLAUDE.md explicitly allows null/sentinel at the decode
   boundary with immediate `Optional` conversion (which the code does).
5. **`ScriptContextBuilder` "fabricates placeholders instead of failing"** (`ScriptContextBuilder.java:224`)
   — `Phase2Validator.findScript` independently fails-closed on out-of-range indices *before*
   the builder runs; the placeholder branches are unreachable for correct txs; documented
   model-limited, enforcement-gated shaping.
6. **`ChainReader` default `awaitNextHeader` 25 ms poll "invites accidental polling"**
   (`ChainReader.java:70`) — a documented fallback for in-memory/test readers; production
   overrides it with the tip-change-signal wait. The reviewer conceded it is fine as-is.
7. **`storage → ledger-conway` "upward dependency inversion"** (`storage/build.gradle.kts:5`)
   — refuted by running the gate (see Reconciliation): it is a legal downward edge.

---

## Per-module assessments (21 slices)

**cbor** — Strong, cohesive leaf: zero runtime deps, both files well under the LOC ceiling,
exemplary Javadoc tying decode-leniency choices to on-chain evidence/audit IDs/regression
tests. Partial on P4: the only true combinator abstraction is `CborDecoder<T>` (cleverly
exploited for underflow-driven mux framing) — no `CborEncoder<T>` twin and no higher-order
`array`/`list`/`optional` combinators, so composition is fluent-but-manual at 383 sites. The
mutable writer buffer is a legitimate streaming builder, not a P2 violation.

**crypto** — Well-considered, heavily documented: rule-10 sourcing respected, KES
forward-secure zeroization thoughtful, the Ed25519 pluggable backend a clean DIP/OCP
solution to the libsodium/BouncyCastle cofactor divergence. Material gaps: the VRF `KeyPair`
un-copied secret key (P2) and a split package across the `crypto`/`crypto-ffi-sodium`
boundary (P4). Most other deviations are deliberate and documented.

**network-mux** — Strong, well-documented. P1 clean: the demuxer is a blocking
virtual-thread read loop and inbound delivery wakes consumers via a `Condition` (no polling).
P4 exemplary: `MuxBearer` is a clean transport abstraction (DIP), `SduHeader` immutable,
ingress caps sourced/justified. The mutable reassembly buffer is a deliberate, documented
perf compromise behind one lock (not a violation). Real issues: unbuffered per-SDU flush
egress; a dead 3-arg ctor and dead `ingress` field; a fire-and-forget ingress thread
`close()` never joins.

**net-proto-a** — Exemplary application of the principles: every protocol message family is
a sealed interface of immutable records; drivers dispatch with exhaustive pattern-matching;
codecs centralize the only unavoidable int-tag dispatch. `byte[]` fields almost universally
copied; `Optional` over null; ChainSync tip-hold genuinely event-driven. Findings are small
consistency gaps; the one clear rule violation is a missing copy on `ChainReader.ServedHeader`.

**net-proto-b** — Generally strong: small single-responsibility codecs, sealed message types,
defensive copies. The Era registry is an exemplary P4/P2 boundary. Defects: the 50 ms tip-poll
in `LocalChainSyncServer` (the exact P1 anti-pattern); `TxSubmission2` records skip the
mandated copy; a self-acknowledged chain-sync state-machine duplication; null-as-variant in
three N2C records.

**storage** — The newer stores (`ImmutableDb`, `RawUtxoStore`, `ChainDb`) are exemplary:
ADR-0006 off-heap block store realised cleanly; `RawUtxoStore` a textbook byte-oriented leaf
with defensive copies and overflow-safe bounds; `ChainDb` replaced a tip-poll with
event-driven `tipVersion`/`awaitTipChange`. Principal debt: the legacy `MmappedUtxo` (lossy,
slated for retirement, the sole `storage→ledger-conway` coupling, a non-substitutable
`AbstractMap`). Secondary: `ImmutableDb.size()` advertises `long` but is int-capped by
`ConcurrentHashMap.size()`.

**consensus** — Strong, well-documented; dependencies flow strictly downward; sum types are
sealed + exhaustive switch; `FixedPoint`/`NonIntegral` an exemplary clean combinator layer;
byte[] records copy. Localized weaknesses: a triplicated/unused-import artifact in
`LeaderElection`; a `HeaderValidator.verify` god-method (CBOR decode + full trust chain in one
90-line body behind a boolean-flag overload chain); stale line-number comments. The mutable
nonce-folding (`GenesisVrfReplay`) and KES state (`ForgeLoop`) are sanctioned, single-threaded,
documented.

**ledger-byron** — Well-documented, predominantly functional: pure static decoders, immutable
Byron values with correct defensive cloning, spec citations + real-mainnet verification notes.
Gaps: three files hand-roll CBOR primitives `CborWriter` already provides (and `ByronAddress`
uses); the `ledger-api` seam is enum-only with no dependents (aspirational). `ByronObft`
error handling collapses distinct decode/consensus outcomes into one boolean/`Optional.empty`.

**conway-tx** — Strong on the functional axis: cert→`TxCert`, redeemer-tag, governance-action
and DRep/voter encoding all use exhaustive sealed-interface switch; meticulous byte-format
docs; clean private value records. Principal deviations are deliberate and documented:
`LedgerValidator`'s mutable shared-UTxO design and 1205 LOC are framed and scheduled in
ADR-0015 with a thread-safety contract in the class Javadoc. Genuine local smells: the
boxed-single-element-array accumulator idiom in the decoders; null-returns + fall-through
resolution in `Phase2Validator`/`ScriptContextBuilder`. No undocumented mutable static state,
no dependency-direction violations.

**conway-state** — Strong, deeply documented. The two sanctioned mutable subsystems
(`LedgerState` cert/stake maps, `Mempool`) each carry an explicit synchronization-contract
Javadoc and keep their mutable surface confined behind a single-writer follow loop;
`LedgerState`'s inverse-closure undo log is clean and bounded. Rewards + governance enactment
are pure functions. Real issues: the known snapshot `referenceScript` gap; several byte[]
records breaking the defensive-copy/equals rule; a few CLEAN nits (malformed Javadoc, fragile
manual field-counting in the gov decoder).

**conway-rest** — Mostly exemplary: small immutable records, sealed + exhaustive switch, a
deliberately-iterative native-script decoder with first-class docs. Weaknesses cluster around
the canonical encoders — the multi-asset regroup logic is reimplemented three times with
subtly different orderings and qualities (one quadratic, one hand-rolling bignum the shared
`CborWriter` does correctly), and one record breaks the byte[] copy rule.

**uplc-cek** — A genuinely functional CEK machine, not a mutable interpreter: sealed
`Term`/`Const`, immutable cons-list environment, immutable value/frame/state records,
exhaustive switch on state — strongly satisfying P2/P3. Weaknesses: internal duplication (a
second copy of the computing-step dispatch for `forceToConst` — the one HIGH), dead/vestigial
state (`skipCompoundType`, `forceCount`, `forceTypes`), and a residual enum-equality if-chain
in `evalBuiltin`. `UplcParser` is tidy but approaching 1000 LOC with data-constructor
duplication.

**uplc-builtins** — `Builtins.java` is **not** a god-class for its dispatch role: the 140-line
`evaluateBuiltin` switch is an exhaustive, cohesive, branch-free dispatch table over the enum
— exactly what P3/P4 want, and ADR-0016 sanctions keeping it as one unit. The real SRP issue
is a second responsibility bolted on: a ~650-line hand-rolled Data-CBOR codec, which is
precisely the seam ADR-0016 (Proposed) schedules for extraction into `DataCbor`. The cost-model
trio is the strongest part — small, immutable, data-driven. Smaller issues: two dead private
helpers, the misleading dead `forceCount()`, a no-op `builtinName()` invoked 98×, the
duplicated length decoders.

**node-follow** — The follow loops are genuinely event-driven (blocking ChainSync/BlockFetch
reads; the only periodic sleeps are sanctioned keep-alives/churn/observation), so P1 is in good
shape — the 50 ms tip-poll smell is gone. Headline issue is P4/SRP: `FullNodeMain.main` is a
~660-line composition-root god-method. `HeaderMonitor`'s `lastFoldedSlot` idempotency guard is
present and documented, but the class does too many jobs and re-parses header CBOR the protocol
layer already decoded. A couple of null-as-sentinel deviations.

**node-n2c** — Generally well-structured: the mux boundary fans each mini-protocol onto its own
virtual thread, `NodeQueryState` is a tidy DIP seam, chain-sync serving is event-driven via
`awaitNextHeader`. Smells: `SnapshotUtxo` carries five responsibilities in 653 LOC; the
byte[]-returning seam uses null sentinels against the avoid-null rule; `LocalStateQueryDispatcher`
conflates wire dispatch with a hardcoded pparams table. Documented concurrency compromises are
deliberate.

**node-rest** — Generally strong: the Mithril verify chain is well-factored with a clear
fail-closed contract; the bench harness uses a clean injectable `StageTimer` (no mutable
static); value records copy byte[]. Weaknesses: untrusted-input error handling that escapes the
documented "any-failure ⇒ false" contract in two JSON verifiers; a god-method
`MithrilSnapshotVerification` with no seam; three near-identical minimal JSON implementations.

**bean-wallet** — The core/UI boundary is the standout strength: `GraphLayout` is a pure,
JavaFX-free, unit-tested geometry engine the view only renders; the send-pipeline records are
immutable value types with documented fee-sizing. Weaknesses are P2/P3 deviations carried over
from non-Java idioms: pervasive sentinel/null returns; a dead `txOutSize` field; byte[] records
not copied; substantial duplication of optimistic-mempool-reflection and fee-iteration between
`SendPanel` and `UtxoGraphView`. The largest UI file (`UtxoGraphView`) is over the LOC bar at 1098.

**xc-event-driven** — The codebase is overwhelmingly event-driven; P1 discipline is strong
(`awaitTipChange`, blocking Condition-await mux loops, slot-boundary forge sleeps). Remaining
polls are mostly justified (keep-alives, backoffs, low-frequency monitoring). The clear
regression is `LocalChainSyncServer`'s 50 ms poll; a 250 ms mempool-reporting poll and a 200 ms
tx-diffusion poll are lower-severity offenders — all curable with one `Mempool` change-signal.

**xc-mutable-state** — Strong P2 discipline: **zero non-final mutable static fields**; pervasive
records/sealed interfaces; the genuinely mutable subsystems all carry accurate
synchronization-contract Javadoc matching the sanctioned-exception policy. The systematic gap is
the byte[] defensive-copy rule (`RawTx`, `LedgerPoint`, `WitnessSet` nested records) vs the
network layer that applies it. One P1 polling smell (`TxSubmission2Client`) and the
`Builtins` 2904-LOC file round it out.

**xc-functional** — Strongly idiomatic where it matters: sealed hierarchies, enum-driven
exhaustive switches, `Optional` in newer APIs. Main P3 smell: `if/else-if instanceof` ladders
dispatching over the **sealed** `ChainSyncMessage` (in `NodeFollower` and the wallet
`ChainFollower`) where an exhaustive switch would be compiler-checked. Recurring secondary smell:
bare `return null` for absence in non-hot-path code (wallet `TransactionBuilder`, an
internally-inconsistent `NodeQueryState`). Hot-path deviations (`Addresses`, `MultiAsset.addInto`,
CBOR tag-switches) are deliberate and documented (not flagged).

**xc-boundaries** — The module graph is largely clean and acyclic: dependencies flow downward,
`consensus` is the correct hub with no back-edge to `node-app`, `cbor`/`crypto` are genuine
leaves, and the `check-dependency-direction.sh` gate is green. Real structural defects: the
`ledger-api` seam is vestigial (no dependents, `BootstrapMode` unused); six files exceed 1000
LOC (`ConwayTx` mixes decode+validation+hashing; `FullNodeMain` has accreted block-production
and monitoring — though `Builtins`/`CekMachine` dispatch via a single exhaustive enum switch,
which is good OCP). A few mutable static fields in the JavaFX wallet launcher are the only clear
immutability violation there.

---

## Prioritized remediation

1. **Dedup the `CekMachine` stepper** (the one HIGH — also closes the uncharged-cost path).
2. **Mechanical P2 byte[]-copy sweep** — `RawTx`, `WitnessSet` nested records, `UtxoEntry`,
   `TxSubmission2`, VRF `KeyPair`, `LedgerPoint`, `BuiltTransaction`, `PoolDistribution`,
   `ChainReader.ServedHeader`, `Point`/`FindIntersect`. Small, high-consistency-value,
   security-relevant.
3. **`MemPackTxOut.writeInteger`** — replace the hand-rolled bignum with `w.writeInteger(amount)`
   (latent byte-divergence vs node on a legal output).
4. **`Mempool.awaitChange`** — one primitive removes all three residual polls (LocalChainSync,
   LocalNodeMain, TxSubmission2).
5. **Combinator extractions** — multi-asset `grouped(Comparator)`, shared chain-sync state
   machine (S18), Byron → `CborWriter`, `Builtins` length-decode, `UplcParser` data-ctor — and
   **`FullNodeMain` / `SnapshotUtxo` / `UtxoGraphView`** decomposition. Incremental,
   behaviour-preserving (tech-debt-ritual candidates).
6. **Cleanups** — `ledger-api` seam (land it or scope it down), `MmappedUtxo` retirement
   (ADR-0010 / STOR-9), dead code (`forceCount`, `determinePosLen`, `skipCompoundType`,
   `txOutSize`, dead mux ctor/field).

All fixes follow the TDD loop (red → green → refactor), on a feature branch, with regression
tests where a bug is fixed (the `MemPackTxOut` and `CekMachine` items qualify).
