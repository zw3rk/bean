---
type: Report
title: Deep code + security review — ledger / plutus / storage / crypto / wallet / index / cloud
date: 2026-07-15
---

# Deep code + security review

**Reviewed:** master @ `03b266328` (2026-07-15).

**Scope — deliberately the modules the 2026-07-13 review excluded.** The prior deep review
([2026-07-13-node-relay-sentry-deep-review.md](2026-07-13-node-relay-sentry-deep-review.md)) covered
node-app follow/forge/p2p/relay, network-protocols, network-mux, consensus, storage-follow, and the
sentry stack, and **explicitly excluded** `ledger-conway`, `plutus-uplc`, `bean-wallet`, `bean-index`,
`cbor`, `crypto`, and the cloud TypeScript. This review covers exactly that un-reviewed remainder,
under the lens the user asked for: **an immutable/functional approach to prevent state bugs**, plus
correctness, security, simplification, and code-reduction/libraryization.

**Method.** Seven independent deep-read passes (two on `ledger-conway`, two on `plutus-uplc`, one each
on `cbor`+`crypto`+`crypto-ffi-sodium`+`storage`, `bean-wallet`+`bean-index`, and the `cloud/`
edge/deploy surface). Every finding is quoted against source with `file:line`. **Each headline finding
below was then re-read and re-verified line-by-line by the reviewer** (marked ✅ **verified**); findings
carried at the sub-agent's stated confidence without an independent re-read are marked ◑ **agent-cited**
(the code is quoted; the reviewer did not personally re-open every one). The two ledger passes and two
plutus passes **independently converged** on the same top findings (cert-ordering, evict-before-validate,
the `BuiltinCbor` over-allocation, the `readBit` truncation) — that agreement is why those are graded
high-confidence.

---

## Executive summary

The codebase is disciplined and, in the reviewed modules, **substantially better than average**: the CBOR
reader is genuinely hardened against adversarial input (iterative heap work-stack with a depth cap,
overflow-safe `advance`, ≥2⁶³ count rejection); coin arithmetic is `long`/`BigInteger` throughout with no
lovelace `int` overflow; the reward calculator uses exact `BigInteger` intermediates cross-checked
bit-exact against real snapshots; mutable static state is limited to two well-documented `volatile` crypto
backends; the LSM store's reader-vs-compaction race is handled by a deliberate lock-free retry; and
`byte[]` defensive-copy hygiene is applied consistently in the hot value types (`Mempool.Tx`,
`Transaction.Output`). No hand-rolled crypto primitive exists (rule-10 holds). The findings concentrate in
a few clear places.

**The single most important theme is a coherent phase-2-enforcement DoS chapter** on the full-validation
producer path — three findings that compound (LED-1 + PLUTUS-1 + PLUTUS-3). It is the standout of this
review and is detailed first.

Beyond that, the material clusters as:
- **Ledger correctness at the epoch boundary / σ** — cert application ignores wire order (LED-2), rewards
  to deregistered accounts aren't routed to treasury (LED-6), retiring-pool distribution and pool-param
  freezing diverge (LED-7/LED-8), and apparent-performance misses the early-Shelley `d≥0.8` cap (LED-9).
  These are exactly the marginal-σ / reward-drift class the project already chases.
- **Wallet security & conformance** — the root private key is printed by `toString()` (WALLET-1), and HD
  derivation is **not** the CIP-1852/BIP32-Ed25519 scheme it documents (WALLET-2, funds-interop).
- **Network-facing DoS** on the optional `bean-index` HTTP/WS servers (unbounded WS reassembly → remote
  OOM; unpaginated queries; default wildcard bind).
- **Native memory-safety** — never-closed confined `Arena`s leak under virtual-thread churn (LOWLVL-2),
  directly relevant to the fleet's 256 MB-tier OOM history; plus a deep-rollback-vs-settler race
  (LOWLVL-3).
- **Cloud edge** — the coordinator never verifies uploaded bodies hash to their content-addressed key
  (CLOUD-1), a body-poisoning primitive for a compromised sentry.

A large **simplification/libraryization** opportunity runs through all modules: three private
re-implementations of the definite/indefinite CBOR iteration, two full certificate decoders over the same
wire, telescoping-constructor sprawl on every HTTP server, a 590-line `instanceof` chain over a *sealed*
type, and two 3,000+-line monoliths.

---

## Fix-first list (adoption/impact × effort)

| # | ID | One-liner | Sev | Verified | Effort |
|---|----|-----------|-----|----------|--------|
| 1 | WALLET-1 | `HdWallet.toString()` prints the root private key | crit | ✅ | 1 line |
| 2 | INDEX-1 | WebSocket continuation frames reassembled with no total cap → remote OOM | crit(dos) | ✅ | 1 cond |
| 3 | PLUTUS-1 | `BuiltinCbor` allocates ~2 GB from an unchecked 64-bit CBOR length | crit(dos) | ✅ | small |
| 4 | LED-1 | Mempool evaluates phase-2 under the *attacker-declared* budget, before the exUnits clamp | high(dos) | ✅ | small |
| 5 | PLUTUS-3 | OOM/SOE (`Error`) escapes `Phase2Validator`'s `catch(Exception)` → not fail-closed | high | ✅ | 1 line |
| 6 | CLOUD-1 | Coordinator never checks uploaded bytes hash to the key → R2 body poisoning | mod | ✅ | small |
| 7 | LOWLVL-2 | Confined `Arena`s in `ThreadLocal` never closed → native leak under vthread churn | mod(mem) | ✅ | small |
| 8 | LED-2 | `Mempool.admit` evicts held valid txs *before* validating the new one | mod(dos) | ✅ | small |
| 9 | WALLET-2 | HD derivation is not the CIP-1852/BIP32-Ed25519 scheme it documents (interop) | high | ✅ | large |
| 10 | LED-6 | Rewards to deregistered accounts credited instead of routed to treasury | mod | ✅ | small |
| 11 | INDEX-4 | Index HTTP surfaces default-bind `0.0.0.0`, unauthenticated (incl. tx submit) | mod | ◑ | config |
| 12 | LOWLVL-3 | Deep-rollback vs off-monitor settler append → wrong block settled + settler death | high | ◑ | small |

---

## Chapter 1 — the phase-2-enforcement DoS (LED-1 + PLUTUS-1 + PLUTUS-3)

Three findings compose into one attack on a **full-validation producer** (`phase2Enforce` defaults `true`,
`Mempool.java:1164`) admitting a Plutus tx from an untrusted N2N `TxSubmission2` peer. On a witness-only
relay the phase-2 path early-returns "unsupported" (`Mempool.validatePhase2`, `Mempool.java:1178`), so the
target is specifically the producer.

**LED-1 — the CEK runs under the attacker's declared budget, before the exUnits clamp.** ✅ verified.
`Mempool.validate` runs `validatePhase2(tx)` **first** (`Mempool.java:1204`), and only later calls
`validator.applyTransaction(...)` (`Mempool.java:1255`), inside which `requireExUnits` (the
`ExUnitsTooBigUTxO` clamp to `maxTxExUnits`) sits at `LedgerValidator.java:825`. `Phase2Validator.evaluateScripts`
evaluates each redeemer with `new ExBudget(redeemer.exUnitsSteps(), redeemer.exUnitsMem())`
(`Phase2Validator.java:165`) — the declared budget straight off the wire (`Redeemer.exUnitsSteps` is a
`long`, `WitnessSet.java:162`), with no clamp. So a hostile 1-MiB-bounded tx that declares
`exUnitsSteps = 2⁶³` and contains a non-terminating UPLC loop spins in the CEK up to ~2⁶³ steps before
`BudgetExhausted`. This runs **under the mempool `synchronized` monitor** (`admit` is `synchronized`, the
mux drives every protocol thread through it), so one tx wedges all mempool traffic. The **block path is
correctly ordered** — `applyBlockTransaction` calls `requireExUnits` (`LedgerValidator.java:225`) *before*
`evaluatePhase2` (`:228`) — so this is a mempool-path-only ordering defect. **Fix:** run
`requireExUnits` (or clamp each redeemer's declared budget to `maxTxExUnits*`) before `validatePhase2`;
ideally move evaluation off the monitor.

**PLUTUS-1 — a crafted `Data` byte-string over-allocates ~2 GB, independent of the budget.** ✅ verified.
`BuiltinCbor.decodeCborByteString` reads an 8-byte CBOR length (`additional==27`) as a *signed* `long`
with no non-negativity/upper bound (`BuiltinCbor.java:472`), then:
```java
if (pos + len > cbor.length) { throw ... }   // len<0 ⇒ pos+len < 0 < length ⇒ NO throw (:475)
byte[] result = new byte[(int) len];          // (int) of the low 32 bits ⇒ huge alloc (:479)
```
Header `0x5b 80 00 00 00 7f ff ff ff` → `len` negative → guard bypassed → `new byte[0x7fffffff]` ≈ 2 GB,
which Java zero-fills before the `arraycopy` fails. It is reachable from a two-instruction script
(`equalsData d d`) — and fires during **cost *measurement***: `ExMemory.dataSize` calls
`decodeCborByteString(cbor).length` (`ExMemory.java:168`), which is computed as *input* to the cost
function **before** the budget ceiling is checked, so even a correctly-bounded budget doesn't stop it. On
the `-Xmx3g` producers this is an immediate memory-pressure/OOM. Contrast the vetted `cbor` module, which
`plutus-uplc` already depends on: `CborReader.readByteString` returns a bounds-checked zero-copy slice
(`CborReader.java:152-159`) and never allocates on an attacker length. **Fix:** reject
`Long.compareUnsigned(len, cbor.length - pos) > 0` before allocating — or route length/skip through
`CborReader`.

**PLUTUS-3 — that OOM escapes the evaluator's catch and is not fail-closed.** ✅ verified.
`Phase2Validator.evaluateScripts` wraps evaluation in `catch (Exception e)` (`Phase2Validator.java:174`),
and `Mempool.validatePhase2` in `catch (RuntimeException e)` (`Mempool.java:1188`). An `OutOfMemoryError`
or `StackOverflowError` is an `Error`, not caught by either; `DeepStack.run` rethrows any `Error` from the
worker (`DeepStack.java:69`). So a residual OOM/SOE from PLUTUS-1 (or any uncapped recursion) propagates
*out* of phase-2 instead of failing the transaction closed — a liveness/consensus hazard rather than a
clean per-tx rejection. **Fix:** widen the catch to `Throwable`/`Error` and map to a phase-2 failure.

> **Net:** on the full-validation producer, a single crafted Plutus tx can (a) spin the CEK under the
> mempool monitor for an unbounded time, or (b) force a ~2 GB allocation during cost measurement that
> then escapes as an uncaught `Error`. Fix all three before flipping live phase-2 enforcement.

---

## Chapter 2 — ledger correctness (`ledger-conway`)

### LED-2 — `applyStakeCerts` applies certificates grouped-by-kind, not in transaction order ✅ verified
`LedgerState.applyStakeCerts` (`LedgerState.java:248-282`) folds registrations, then delegations, then
pool-registers, pool-retires, and **deregistrations last**, regardless of wire order (the decoder
`StakeDelegationCerts.decodeCertificates` buckets by kind, discarding order). cardano-ledger applies DELEG/POOL
certs strictly in tx order. Two valid intra-tx patterns then diverge:
- `[dereg C, reg C]` (legal: dereg needs registered, then reg needs unregistered). Chain ends with C
  **registered**; bean runs `addRegistered(C)` (a no-op on an already-registered C, `LedgerState.java:368`)
  then `removeRegistered(C)` last → C **unregistered**, its delegation/deposit dropped → C's stake vanishes
  from the next frozen mark → **σ under-count** (the #158/#159 marginal-leadership class).
- `[pool_retirement P, pool_registration P]` — chain: re-registration cancels the retirement, P stays;
  bean schedules the retirement *after* the (no-op) cancel → P is reaped at the boundary → σ=0 for P.

**Fix:** carry `Certificates.certs()` (which preserves order — `CertState.applyCertificates` already folds
correctly in order) into `applyStakeCerts` and fold per-cert. Uncommon but valid input; value conservation
is unaffected (it uses counts), so the blast radius is leadership σ.

### LED-3 — `Mempool.admit` evicts held valid txs *before* validating the incoming one ✅ verified
`admit` calls `evictToFit(tx.size())` (`Mempool.java:662`) — which permanently removes the oldest held txs
(`Mempool.java:1335`, `removeAccepted`) — **before** `validate(tx)` (`Mempool.java:671`); a rejection at
`:672` returns without restoring the evictions. With the mempool near `maxBytes`, an attacker streams
large (<1 MiB) **invalid** submissions; each evicts ~1 MiB of honest queued txs from the arrival front and
is then rejected, so the valid mempool is drained by garbage that never enters. This inverts the #135
anti-wedge backstop into a DoS lever. **Fix:** validate first, or snapshot-and-restore the evicted entries
on rejection.

### LED-4 — mint amounts are not bounded to signed `int64` (accept-what-node-rejects) ✅ verified
`ConwayOutputCodec.requireAmountDomain` rejects only zero for mints (`ConwayOutputCodec.java:346`), while
amounts are decoded as full unsigned/signed 64-bit via `CborReader.readBigInteger`. The Conway CDDL types
mint as `nonZeroInt64` (`−2⁶³ … 2⁶³−1`) and cardano-node rejects out-of-range at deserialization, so bean
accepts a mint in `[2⁶³, 2⁶⁴−1]` (or `< −2⁶³`) that the network drops — potentially forging a block the
network rejects (self-orphaning). Output `positive_coin` is correctly full-unsigned-64. **Fix:** for mint,
reject `amount.bitLength() >= 63`.

### LED-5 — `applyBlockTransaction` overrides the block's `is_valid` with bean's phase-2 verdict ◑ agent-cited
`LedgerValidator.java:229`: `if (!blockTx.valid() || !phase2.valid()) applyInvalid(...)`. For a *followed*
block the chain's `is_valid` is authoritative and live phase-2 is monitor-only (§M5); today the only
production caller is the monitor `BlockValidator` over a throwaway overlay, so no live corruption. But a
bean-side phase-2 false-negative (e.g. a flat-decode desync) flips the tx to collateral-consumption in the
overlay, cascading spurious `BadInputsUTxO` on every later tx spending its outputs — and any future caller
applying real state inherits a silent consensus divergence. **Fix:** honour `blockTx.valid()` for the
state transition; report `phase2.valid() != blockTx.valid()` as a monitor signal only.

### LED-6 — rewards to deregistered accounts are credited, not routed to treasury ✅ verified
`LedgerState.applyRewardUpdate` credits every entry unconditionally (`mergeReward(e.getKey(), e.getValue())`,
`LedgerState.java:1298`); `refundExpiredProposalDeposits` likewise (`LedgerState.java:1391`). cardano-ledger's
`applyRUpd` folds rewards to accounts deregistered between the go-freeze and the boundary into the treasury.
Bean is **internally inconsistent**: `reapRetiredPools` does the correct branch — `if
(registeredStake.contains(rewardCred)) mergeReward(...) else treasury += poolDeposit`
(`LedgerState.java:513-518`). So treasury drifts low vs the node whenever a delegator deregisters mid-epoch
(common), and a phantom reward accrues to a credential that resurrects on re-registration. **Fix:** apply
the same registered-else-treasury branch in `applyRewardUpdate` and both proposal-refund paths.

### LED-7 / LED-8 — no per-snapshot pool params: retiring pools drop from the distribution; reward calc uses live-mutated params ◑ agent-cited
`poolDistributionForEpoch` filters the frozen snapshot by the **live** `registeredPools`
(`LedgerState.java:1571`), and `reapRetiredPools` removes from `registeredPools` immediately
(`LedgerState.java:521`) — so a pool retired *into* an epoch, whose stake is still in that epoch's `set`
snapshot, drops from bean's distribution while the node keeps it electable (the `SnapShot` carries its own
frozen `ssPoolParams`). Mirror image: `putPoolParams` overwrites the reward-frozen `poolParams`
in place on a followed re-registration (`LedgerState.java:428`), and `computeRewardUpdate` feeds that
live-mutated map to `RewardsCalculator` as the *go*-snapshot params, so a mid-epoch cost/margin/pledge
change is used a boundary early. Both are the same structural gap. **Fix:** freeze per-pool VRF/params with
each `StakeSnapshot`.

### LED-9 — `apparentPerformance` is missing the `d ≥ 0.8 ⇒ 1` cap ✅ verified (narrow scope)
`Rewards.apparentPerformance` computes `blocksRatio · activeStake / poolStake` with no `d` cap
(`Rewards.java:98-103`); `d` is threaded only into `efficiency` (`RewardsCalculator.java:85`).
cardano-ledger's `mkApparentPerformance` returns `1` when `d ≥ 0.8`. This bites **only** on from-genesis
mainnet reward replay of early-Shelley epochs (~208–221, where `d` interpolates 1.0→0.8); on the d=0 Praos
nets bean runs today it is inert. **Fix:** pass `d` into `apparentPerformance`, return `Ratio.ONE` for
`d ≥ 4/5`.

### LED-10 — value conservation double-charges `poolDeposit` for two registrations of the same pool in one tx ◑ agent-cited
`LedgerValidator.java:1244-1251` loops `certs.certs()` adding `poolDeposit` for each `PoolRegister` not in
the **pre-tx** `certState`; `[pool_registration P, pool_registration P]` (valid: first charges, second is a
re-registration and charges nothing) is double-charged → `ValueNotConserved` false-reject. **Fix:** track
tx-internal registered pool ids in a local set while looping.

### LED-11 — miscellaneous adversarial-input / robustness gaps ◑ agent-cited
`StakeDelegationCerts.readRewardAccount` indexes a decoded byte string with no length guard (`addr[0]`,
`System.arraycopy(addr,1,...,28)`, `StakeDelegationCerts.java:444`) → `AIOOBE` (not a `CborException`) on a
truncated reward account on the follow path — while the consensus-path sibling `ConwayTx.readRewardAccount`
correctly rejects non-29-byte. Related `readUInt`-into-`long` sentinels: a wire slot ≥ 2⁶³ flips negative
and is read as "unconstrained" (`ConwayTx.java:354/372/404`), and `total_collateral = 0` is
indistinguishable from absent (`LedgerValidator.java:327`) — both accept-what-node-rejects edges. And
`ScriptContextBuilder` *clamps* an out-of-range redeemer index to the last element
(`ScriptContextBuilder.java:388,410,416,612,625`) where the node fails with `ExtraRedeemers` — inconsistent
even within the file (`certAtForCert` throws). **Fix:** length-guard the reward account; reject non-negative-long
overflow; fail redeemer-pointer resolution uniformly.

---

## Chapter 3 — plutus-uplc (beyond Chapter 1)

### PLUTUS-2 — `readBit`/`writeBits` truncate a `BigInteger` index via `longValue()` before the bounds check ✅ verified
`BuiltinBitwise.readBit`: `long bitIndex = idx.longValue();` then the bounds check
(`BuiltinBitwise.java:93-94`); `writeBits` identically (`:112-113`). `BigInteger.longValue()` keeps the low
64 bits, so an index `2⁶⁴` becomes `0` and passes, returning/writing bit 0 — where CIP-122/the node treats
`i ≥ 8·len` as an evaluation error. These are constant-cost builtins so the budget doesn't intervene → an
accept↔reject flip on a live V3 chain (fork-class). The siblings `shiftByteString`/`rotateByteString`
correctly use `longValueExact()` (`:151,:194`). Related: the flat decoder truncates a VAR de-Bruijn index
with `(int) idx` after accepting 63 bits (`UplcFlatDecoder.java:215`). **Fix:** compare the full
`BigInteger` against `[0, 8·len)` before narrowing (or `intValueExact()` → out-of-range error).

### PLUTUS-4 — `ExMemory.dataSize`/`dataNodeCount` recurse over attacker `Data` with no depth cap ◑ agent-cited
`ExMemory.java:165,197` recurse through `decodeCborList`/`Map`/`Constr` with no `MAX_DATA_DEPTH` guard,
unlike the three structurally-identical siblings that all carry it (`BuiltinCbor.skipCborValue:776`,
`canonicalizeData:953`, `BuiltinData.dataStructEquals:174`). Bounded today only implicitly by the DeepStack
worker + the tx-size cap. **Fix:** thread a `depth` and cap at `MAX_DATA_DEPTH` for parity.

### PLUTUS-5 — miscellaneous fragility ◑ agent-cited
Special-builtin cost is charged with an empty size vector (`CekMachine.java:700`) — correct only because the
special set is all `constant_cost`; a future size-dependent cost would `AIOOBE`. `parseConstType` reads
type-application tags without the bounds guard its own entry has (`UplcFlatDecoder.java:329,334,337`) → a
truncated constant type throws a generic `IndexOutOfBoundsException` rather than the intended clean decode
error (still fail-closed on the worker).

---

## Chapter 4 — storage / crypto (`storage`, `crypto`, `crypto-ffi-sodium`, `cbor`)

**Rule-10 sweep: clean.** No hand-rolled crypto primitive; `Sum6Kes`/`SchnorrBip340`/`BlsVote` are
compositions over vetted libraries (the sanctioned pattern). VRF sizes are queried not hard-coded, every
native rc is checked, BLS uncompress does the explicit subgroup check, and the FFI arenas copy results out
before close (no use-after-free in the per-call paths).

### LOWLVL-2 — per-thread confined `Arena`s are never closed → native leak under virtual-thread churn ✅ verified
`SodiumEd25519` and `SodiumBlake2b` keep a `ThreadLocal<Scratch>` whose `Arena.ofConfined()` is documented
"never closed — it lives as long as its thread" (`SodiumEd25519.java:80-97`, `SodiumBlake2b.java:67-83`). A
confined arena's native memory is freed **only** by `close()`; when a thread dies the `Scratch` becomes
unreachable but its malloc'd segments are never reclaimed (only `Arena.ofAuto()` is GC-managed). The
"handful across the worker pool" assumption holds on the bounded from-genesis fork/join pool, but these are
the production backends (`NativeCrypto` installs both) and the node verifies/hashes on per-connection
**virtual threads** — each dead peer-connection thread leaks its scratch, and the hash scratch grows to the
largest block body it ever hashed (~90 KB). This is a steady leak on a churning relay/sentry — directly
relevant to the 256 MB fly tier's OOM history. **Fix:** a bounded `Scratch` pool, or `Arena.ofAuto()` for
scratch, or a fresh confined arena per call when `Thread.currentThread().isVirtual()`.

### LOWLVL-3 — deep rollback races the off-monitor settler append → wrong block settled + settler death + wedge ◑ agent-cited
`ChainDb`'s settler appends to the `ImmutableDb` **off the monitor** (`ChainDb.java:373`), re-checking the
front only *after* (`:377`). The safety argument holds for the structural (`allowDeepRollback=false`) path,
but `rollbackTo(hash, true)` (the #183 trusted re-anchor, `ChainDb.java:477`) can clear the fragment mid-append.
Then the abandoned fork's block is durably settled (the #52 hazard), and when the new fork's block at the
same height settles, `ImmutableDb.append` throws `out-of-order append` (`ImmutableDb.java:180`), which
propagates out of the un-try/catch'd `settleLoop` and **kills the settler daemon** → the fragment grows
until every `addBlock` parks forever (silent wedge). **Fix:** a `settleInFlight` flag making deep rollback
mutually exclusive with an in-flight settle; wrap `settleLoop` in try/catch (log + retry).

### LOWLVL-1 — `SchnorrBip340Native` calls `secp256k1_context_create(0)` → `abort()` (latent: dead code) ✅ verified
`SchnorrBip340Native.java:85` passes `flags=0`; libsecp256k1 requires `flags & TYPE_MASK == TYPE_CONTEXT (1)`,
so `0` invokes the default illegal-arg callback → `abort()` (SIGABRT kills the JVM), making the NULL check
below unreachable. Confirmed **dead code** — the only repo reference is a Javadoc `{@link}` in
`Bls12381.java:39`, no caller. **Fix:** pass `1` + a `static final` context (contexts are verify-thread-safe),
or delete the class until the future migration.

### Storage moderate bugs ◑ agent-cited
- **LOWLVL-4** `UtxoRun.build` materializes every index record on the heap and re-sorts an
  already-sorted merge stream (`UtxoRun.java:146`), so oldest-level compaction heap ∝ total UTxO size —
  violating ADR-0022's bounded-heap charter at mainnet scale. Add a streaming sorted-input build path.
- **LOWLVL-5** `ImmutableDb.loadIndex` leaks a `FileChannel` per segment on a corrupt sidecar (the catch
  clears the map without `Segment::close`, `ImmutableDb.java:561`).
- **LOWLVL-7** `ImmutableDb.close()` is unsynchronized against `append` — safe only because `ChainDb.close`
  joins the settler first; any other caller can write a half-updated sidecar. One-word `synchronized` fix.
- **LOWLVL-12** `dropSegment` busy-spins unbounded while holding the store monitor (`ImmutableDb.java:393`);
  bound it like `LsmUtxoStore.closeQuietly` (leave-the-mapping fallback).
- **LOWLVL-8** `CborReader(src, offset, limit)` doesn't validate its bounds, so `limit > src.byteSize()`
  turns a decode into a raw `IndexOutOfBoundsException` that escapes the framing layer's
  `CborException`/`CborUnderflowException` classification (`CborReader.java:54`).

### Crypto hygiene ◑ agent-cited
- **LOWLVL-9** low-S / 64-byte-compact / msg-32 canonicality lives only in the Plutus caller
  (`BuiltinCrypto`), not in `Secp256k1` itself (`Secp256k1.java:64`), which accepts high-S and DER — a
  footgun for any second caller. Move the checks down (or add `verifyCanonical`).
- **LOWLVL-10** VRF secret bytes aren't zeroized in freed native buffers (`SodiumVrf.copyIn`); `Sum6Kes.update`
  clones `rightSeed` on every evolution, multiplying un-wipeable heap copies of live seed material
  (`Sum6Kes.java:274`).
- **LOWLVL-11** `Ed25519`/`Blake2b.setBackend` aren't latched — the consensus-critical verifier can be
  swapped at any time by any code/test (CRY-1 exists precisely because BC/libsodium accept sets differ).
  Latch it (throw on install-after-first-use).

---

## Chapter 5 — bean-wallet & bean-index

### WALLET-1 — `HdWallet.toString()` prints the root private key ✅ verified (critical)
`HdWallet.java:151-154`: `return "HdWallet[root=" + HEX.formatHex(rootKey.key()) + "]";`. Any log line,
exception message, or debugger touching an `HdWallet` emits the **root private key** in hex — full,
permanent wallet compromise for anyone reading the log. **Fix:** `"HdWallet[root=***]"`, and pin
`ExtendedKey` with a test.

### WALLET-2 — HD derivation is not the CIP-1852/BIP32-Ed25519 scheme it documents (interop) ✅ verified
`Bip32Ed25519` documents "BIP32-Ed25519 (Icarus) … CIP-0003" but implements a bespoke single-HMAC chain:
`fromSeed` takes the first 32 bytes of the BIP-39 seed and clamps (`Bip32Ed25519.java:49-59`);
`deriveHardened`/`deriveNonHardened` do one `hmacSha512AndClamp` keeping a 32-byte clamped key with
**big-endian** indices (`:65-89`). The real scheme uses **64-byte extended keys** (kL‖kR), child
`kL = kL_parent + 8·trunc28(Z_L)` (scalar addition), **little-endian** indices, and PBKDF2-over-entropy
master-key generation. Worse, `deriveNonHardened` derives the child from `Ed25519.derivePublicKey(parent.key())`,
which treats the value as an RFC-8032 *seed* (re-hashed) — so there is no linear parent→child scalar
relation and public-key derivation (the defining BIP32-Ed25519 property) is impossible. Bean is internally
self-consistent (it recovers its *own* wallets), but a Daedalus/Yoroi/Eternl/hardware-wallet mnemonic
restored in bean derives the wrong addresses (funds appear lost), and a bean mnemonic can't be restored
elsewhere. **Fix:** implement the real V2 scheme cross-checked against `cardano-addresses` CIP-1852 vectors;
until then, remove the CIP claims and warn on import/export.

### WALLET-3/4 — secret-material handling ◑ agent-cited
`--mnemonic <words>` is a CLI arg (visible in `ps` for the daemon/gui lifetime, `App.java:75-81`); the vault
passphrase is copied into an un-zeroizable `String` (`new String(passphrase)`, `WalletVault.java:156`) and
the serializer's `ByteArrayOutputStream` buffer (holding every mnemonic) is never wiped. The vault crypto
itself (scrypt N=2¹⁵ + AES-256-GCM, random salt/IV, fail-closed tag) is sound.

### WALLET-5..9 — tx-construction correctness ◑ agent-cited
The signer falls back to a *positional guess* on an address-lookup miss and its lookup table is built only
from **enterprise** addresses, so any base-address UTxO signs with the wrong key → `MissingVKeyWitnesses`
(`Signer.java:46`, `HdWallet.java:128`); ADA→lovelace goes through `double` truncation
(`(long)(parseDouble*1e6)`, `SendPanel.java:219`) losing a lovelace on ordinary inputs like `"4.10"`;
`TransactionBuilder.build()` can emit sub-min-UTxO dust change (its sibling `buildExplicit` checks, it
doesn't); the coin-selection fee estimate under-counts per-input cost ~3.4× (`200 + inputCount*42`,
`CoinSelector.java:96`) → spurious `InsufficientFunds`; and `send` hardcodes magic 2 and passes wall-clock
epoch-seconds where a slot is expected (no real TTL, `App.java:262`). Wallet-focused, not consensus, but
each is a real user-facing defect.

### WALLET-10 — `HdWallet.pathCache` is an unsynchronized lazily-built `HashMap` used from virtual threads ◑ agent-cited
`HdWallet.java:37,119-137`: signing runs on ad-hoc `Thread.startVirtualThread` from both `SendPanel` and
`UtxoGraphView`; two concurrent sends mutate the nested `HashMap`s with no contract → torn cache / CME.
**Fix:** `ConcurrentHashMap` + `computeIfAbsent`, or eager precompute.

### INDEX-1 — WebSocket continuation frames reassembled with no total cap → remote OOM ✅ verified (critical)
`WebSocketFraming.java:112-135` caps each *frame* at 16 MiB (`readPayload`) but the continuation loop
`buf.write(cont)` never checks the accumulated `buf.size()`. An unauthenticated client streaming FIN=0
frames grows `buf` until the JVM OOMs — one cheap connection kills the indexer (shared JVM with ingest).
**Fix:** enforce `buf.size() + cont.length <= MAX_PAYLOAD` (close 1009).

### INDEX-2/4/5/6 — network-facing DoS & exposure ◑ agent-cited
- **INDEX-4** with `--bind-host` unset, Kupo/Ogmios/UtxoRPC/Rich/Cardanoscan bind **0.0.0.0**
  (`bindHostOrNull` → wildcard, `BeanIndexMain.java:3459`, `JdkHttpTransport.java:68`) unauthenticated —
  including Ogmios `submitTransaction` into the node. The WS server alone defaults to loopback. Default all
  to `127.0.0.1`.
- **INDEX-5** unbounded query cost / unpaginated responses / unbounded RPC batch, some while holding the
  read lock (`ScanAddressApi.utxoList`, `OgmiosRpc` `addresses` array, `CardanoscanHttpServer`) — one whale
  address (10⁵–10⁶ UTxOs) or a 10k-address Ogmios call allocates hundreds of MB and stalls writers. The
  `Page` machinery exists (clamped to 1000) — these routes just don't use it.
- **INDEX-2** WS upgrade `readLine` is unbounded with no read timeout (slow-loris / pre-upgrade OOM,
  `OgmiosWebSocketServer.java:431`). **INDEX-6** `JsonParser` recurses with no depth cap (per-request
  `StackOverflowError`, mitigated by a `Throwable` catch, `JsonParser.java:51`).

### INDEX-3 — HTTP request threads read the accounting projection / LedgerState with no synchronization ◑ agent-cited
`LedgerAccountingProjection` is documented thread-confined to the index-writer thread
(`LedgerAccountingProjection.java:73`), and the bus delivers folds **outside** the ingest lock
(`ChainEventBus.java:26`), but the Cardanoscan pool/account/gov routes read mutable writer-thread state
directly (`accounting.lifetimePoolRewardsOf`, `ledger().liveDelegatedStake`, `ScanPoolApi.java:131-227`) —
plain `HashMap`s mutated by `merge()` during `apply()` and `Map.copyOf`'d on request threads → intermittent
`CME`/500s and, worse, silently inconsistent σ/reward numbers at an epoch boundary. **Fix:** publish
immutable per-block snapshots (the house "thread-safety through immutability" style), or one shared lock.

### INDEX-8 — `ChainEventBus.publish` swallows subscriber exceptions with no logging ◑ agent-cited
`catch (RuntimeException ignored) {}` (`ChainEventBus.java:41`) silently drops a failed fold — every
projection folds inside this silencer. A thrown `apply` (e.g. accounting's own non-monotonic guard) makes
the block silently un-folded; trackers without a degrade gate corrupt silently until reopen. This is a
concrete mechanism behind the known "projections empty/degraded after reopen" issue. **Fix:** log
(rate-limited) subscriber + event point + exception; a poison counter marks the projection degraded rather
than dropping events invisibly.

---

## Chapter 6 — cloud edge (`cloud/`)

**Headline: no unauthenticated write path exists** — auth gates fail closed, ClickHouse SQL is uniformly
parameter-validated/regex-guarded (SQLi-clean, including the second-order cron INSERT from decoded R2
bodies), R2 keys reject traversal, secrets are Wrangler/fly secrets (none committed), XSS is escaped +
strict CSP, and bearer/HMAC compares are constant-time. The exposure is under the **compromised-sentry**
model.

### CLOUD-1 — the coordinator never verifies uploaded bytes hash to the content-addressed key ✅ verified
`putBody` stores whatever bytes arrive under the caller-named key with only a size check and **no**
`blake2b(bytes) == idhex` (`coordinator-cf/src/worker.ts:175-193`). Combined with first-writer-wins (`claim`
returns SKIP once the object exists, `:163`), public immutable serving (`cache-control … immutable`,
`:209`), and trusted downstream decode (`/v1/block-contents`, `/v1/tx-detail`, and the cron's ClickHouse
INSERT), a fleet-token holder (any sentry, or a compromised one) can `claim` a real block hash before the
honest capturer and `PUT` arbitrary bytes, permanently poisoning that body edge-cached for a year. **Fix:**
recompute the content hash in `putBody` and reject on mismatch — restoring the content-addressing invariant
the rest of the system assumes.

### CLOUD-2/3/4 — coordinator hardening ◑ agent-cited
No rate limit on the coordinator host (absent from the Cloudflare ruleset, unlike sentry-api) + an open
`network` charset → R2 denial-of-wallet by a token holder looping `claim→put` with random keys
(`worker.ts:250`); a single fleet-wide `AUTH_TOKEN` reused as both bearer *and* HMAC signing key (one
compromised sentry = full coordinator access, no per-node revocation, `worker.ts:30`); and the coordinator
echoes raw exception messages to clients (`worker.ts:119`) unlike the sanitized sentry-api. **Fixes:** add
the coordinator to the rate-limit ruleset + an allowlisted `network`; per-sentry identity with a
server-only capability key; generic 500 + correlation id.

---

## Simplification / deduplication / libraryization

The strongest cross-cutting cleanup opportunities (quality only — no behaviour change):

1. **One CBOR iteration helper, not five.** `ConwayCbor.forEachItem`/`forEachMapEntry`/`forEachByteKey`
   already exist, yet `StakeDelegationCerts`, `DelegationCerts`, `ConwayTx` (×3), `SnapshotLoader` (×3),
   and `BuiltinCbor` (in plutus) each hand-roll the same definite/indefinite walk — and the copies have
   **diverged in security-relevant ways** (PLUTUS-1 allocates where `CborReader` slices;
   `HardForkApplyTxErrCodec` decodes only definite lengths while its encoder emits indefinite >23-element
   collections, a round-trip gap). Consolidate on `ConwayCbor`/`CborReader`.
2. **Two full certificate decoders over the same wire** (`ConwayTx.decodeCertificates` ≈215 lines +
   `StakeDelegationCerts.decodeCertificates` ≈130 lines) — one shared single-pass decoder emitting both
   projections removes ~130 lines and eliminates the LED-2/LED-11 divergence-of-two-decoders risk.
3. **A `sealed`-type `switch`, not a 590-line `instanceof` chain.** `OgmiosRpc.submitFailure`
   (`OgmiosRpc.java:395-983`, half the file) is `if (x instanceof ConwayApplyTxErr.Foo)` ×50 over a
   `sealed` interface — the house rule mandates exhaustive `switch`, which would also compile-flag any new
   error variant currently falling into the untyped tail.
4. **Telescoping-constructor sprawl** — 10 constructors on `CardanoscanHttpServer`, 9 on `RichHttpServer`,
   8 on `Transaction`, plus `BeanIndexMain.Servers.start` overloads — collapse to a `record Deps(...)` +
   `withX` (~400 lines across the four servers).
5. **Two 3,000+-line monoliths to split** — `BeanIndexMain` (3,495 lines; concrete seams: accounting
   wiring, projection checkpoints, anchor archive, server bundle) and `LedgerState` (1,910 lines; live
   mutation+undo / bootstrap seam / checkpoint codec). Both exceed the project's 1,000-line guideline.
6. **Small dedups:** `LedgerValidator.u64`/`TWO_POW_64` duplicates `ValueConservation.u64`;
   `applyBlockTransaction` vs `applyTransaction` duplicate the 10-rule pipeline (drift = latent rule-gap);
   `RawUtxoStore`/`UtxoRun` share copy-pasted binary search + three copies of `readFullyAt`/`writeFullyAt`
   (and `RawUtxoStore.build` is missing the fsync `UtxoRun.build` has); `Mempool.ebTxRefs` re-hashes a body
   whose txid it already holds. Dead code: the five BLS aggregate stubs, `OffHeapHashMap` (superseded by
   `LsmSortedStore`), and `SchnorrBip340Native`.

## Immutability / state-mutation hazards (the user's core lens)

The house rules (immutable records, sealed `switch`, defensively-copied `byte[]`, no mutable static, no
live-view accessors) are **mostly honoured** — verified good in `Mempool.Tx`, `Transaction.Output`, the
reward calculator, and the LSM store. The exceptions found:
- `Transaction.Input` — the **key type of every UTxO map** — does not defensively copy `txId` and its
  accessor returns the internal array undocumented (`Transaction.java:275`); a mutated key silently corrupts
  the map. (`LedgerState`'s `stakeSnapshots()`/`incremental*` accessors return live views, contract-by-comment
  only.)
- `HdWallet.pathCache` (WALLET-10) and the bean-index accounting reads (INDEX-3) are mutable state shared
  across virtual threads with no contract.
- The `crypto` backend statics are settable at any time (LOWLVL-11) — latch them.
- Several `byte[]`-bearing records keep reference `equals`/`hashCode` (`OperationalCert`, `StoredBlock`,
  `ChainDb.Block`) — unsafe as map keys; `UtxoKey`/`HashKey` show the right content-based pattern.

## What's good (calibration)

- **CBOR reader** is genuinely adversarial-input-hardened (iterative heap work-stack + 2¹⁶ depth cap,
  overflow-safe `advance`, ≥2⁶³ count rejection, reserved-info rejection, tag-24 byte preservation).
- **Coin arithmetic** is `long`/`BigInteger` end-to-end; `requireValueConservation` sums as unsigned-64
  `BigInteger` and `ValueConservation` uses `Math.addExact`/`multiplyExact`.
- **RewardsCalculator** uses exact `BigInteger` intermediates and is bit-exact vs real snapshots
  (`deltaReserves` asserted live) — with a documented regression guard against a past simplification.
- **Rule-10 holds** — no hand-rolled primitive; VRF sizes queried not hard-coded; every native rc checked;
  BLS subgroup checks present; FFI arenas copy out before close.
- **LSM store** reader-vs-compaction is a sound lock-free retry against an atomically-swapped run list; the
  `Segment` retire/inflight handshake is a correct volatile protocol.
- **Cloud edge** SQLi/traversal/secret/XSS/auth surfaces are clean; the one real gap is CLOUD-1.

---

## Verification legend

✅ **verified** = the reviewer re-opened the cited source and confirmed the finding line-by-line
(LED-1..4, LED-6, LED-9; PLUTUS-1..3; LOWLVL-1..2; WALLET-1..2; INDEX-1; CLOUD-1).
◑ **agent-cited** = the sub-agent quoted the source and the reviewer accepted the quoted evidence without
an independent re-open; these are high-signal but warrant a confirming read before a fix lands.
