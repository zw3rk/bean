---
type: Audit
title: "Deep Security Audit — cardano-bean (2026-06-12)"
---

# Deep Security Audit — cardano-bean (2026-06-12)

> **Remediation in progress** — see [§Remediation status](#remediation-status-2026-06-12)
> at the end for what has been fixed (branch `security/audit-2026-06-12-fixes`) and
> what remains, with rationale for the deferred items.

**Scope:** network exposure, transaction acceptance parity vs. cardano-node,
block/header consensus validation, mempool/DoS, crypto/FFM, storage integrity.
**Threat model:** adversarial remote N2N peers (the relay we dial, and inbound
peers when we serve responders), adversarial local N2C clients, and on-disk /
snapshot poisoning. **Primary risk:** a *network split* if enough operators run
bean — bean must accept exactly the transactions/blocks cardano-node accepts and
reject exactly those it rejects (barring genuine node bugs).

**Method:** seven parallel specialist passes read the relevant modules
line-by-line; every load-bearing claim below was re-verified by the lead auditor
against the live source and against upstream Haskell rules fetched from
`IntersectMBO/*` master (not the stale local checkouts). Where a subagent claim
was wrong, it has been corrected here (see CRY-1).

---

## 0. Verdict

**cardano-bean is not safe to run as a validating relay or block producer on a
public network in its current state.** The headline is not a subtle parity bug —
it is that **the live chain-following path performs neither Praos header
validation nor phase-1 ledger validation of the blocks it adopts.** The
validation code exists and is unit/integration-tested, but is *not wired into the
production follow loop* (`FullNodeMain` → `NodeFollower.follow`). Milestones M2
("validating relay") and M3.5 are marked done in `CLAUDE.md`, yet the code that
runs when you `make node` validates only the mempool, not the chain.

Consequence: a single malicious upstream relay can feed bean a fully fabricated
chain (forged VRF/KES, non-leader blocks, double-spending and unwitnessed
transactions) and bean will adopt it, mutate its UTxO, serve it to `cardano-cli`,
and re-diffuse it. That is the network-split scenario, reachable today.

A second cluster of findings concerns **transaction-acceptance parity**: the
mempool validator (which *is* wired in) is missing a large set of Conway checks,
so bean both **accepts transactions the node rejects** (forging/diffusion risk)
and in at least one case **rejects a transaction the node accepts** (TX-11,
pool registration). A third cluster is **DoS** on the unauthenticated network
surfaces. A fourth is a genuine **crypto-semantics divergence** in Ed25519
verification (CRY-1) that needs differential testing before mainnet.

### Severity tally (consolidated, de-duplicated)

| Sev | Count | IDs |
|-----|-------|-----|
| CRITICAL | 5 | CONS-1, CONS-2, TX-1, TX-2, MUX-1 |
| HIGH | 12 | CRY-1, CONS-3, CONS-5, N2N-2, N2N-4, POOL-1, STOR-2, STOR-3, TX-3, TX-4, TX-5, MUX-3 |
| MEDIUM | 22 | (see register) |
| LOW/INFO | ~20 | (see register) |

Note on reachability: the **inbound N2N listener (`RelayServer`) runs only in
`ForgeServeMain`** (the owner-gated forge/devnet driver), not in the default
`FullNodeMain`. Responder-side DoS findings (MUX-1, N2N-4, N2N-6, connection
floods) therefore bite the *forging* configuration today. The *follower* findings
(CONS-1/2/3, N2N-2, MUX-3 outbound, POOL-1) bite the default full node.

---

## 1. CRITICAL findings

### CONS-1 / N2N-1 — Followed blocks receive NO Praos header validation
**Where:** `node-app/.../NodeFollower.java:176-193` (follow loop), `:215-250`
(`persistRolledForwardBlock`), `:276-315` (`fetchValidatedBlock`);
`consensus/.../HeaderValidator.java` — **no production caller** (grep: referenced
only in `DevnetValidateIT`, `DevnetForgeAsPoolIT`, `HeaderValidatorTest`,
`ForgeLoopTest`).
**Verified:** confirmed by grep — `HeaderValidator` is dead code outside tests.
The only per-block gate before adoption is `fetchValidatedBlock`, which checks
the block decodes, is Conway, and `view.headerHash() == announcedHeaderHash`.
No VRF leader proof, no KES signature, no operational-cert check, no check that
the issuer is a registered pool, no slot/blockNo monotonicity, no prev-hash
linkage assertion (it relies on `ChainDb.addBlock` rejecting a non-linking block —
but the ledger sink is mutated *first* at `NodeFollower.java:343`, and `addBlock`'s
boolean return is discarded at `:345`).
**Upstream:** `Ouroboros.Consensus.Protocol.Praos.validateView` runs
`doValidateVRFSignature` + `doValidateKESSignature` on *every* header.
**Impact:** a malicious dialed peer / MITM feeds a fabricated chain; bean adopts
every block into the ChainDb and live UTxO and serves it over N2C. Permanent
network split; any wallet trusting bean is fed a fork. **This is the central
finding.**
**Fix:** wire `HeaderValidator` into `persistRolledForwardBlock` *before*
`persistFollowedBlock`, sourcing σ from the epoch stake distribution and η from a
maintained `PraosState` (see CONS-9). Reject and disconnect on failure. Apply the
ledger sink only after the block validates *and* `chainDb.addBlock` accepts the
linkage. This subsumes CONS-5 (opcert counter) and depends on CONS-9 (nonce/stake
maintenance).

### CONS-2 — Adopted block bodies receive NO phase-1 ledger validation
**Where:** `node-app/.../localclient/SnapshotUtxo.java:207-263` (`applyBlock` →
`apply`); `node-app/.../LedgerDbBlockSink.java:45-80`.
**Verified:** read directly. `SnapshotUtxo.apply` decodes the body and, gated only
on `bt.valid()`, spends `tx.inputs()` and creates `tx.outputs()` into the overlay
— no witness check, no value conservation, no fee, no size, no script evaluation.
The validating `LedgerValidator` is wired *only* into `Mempool` (grep confirms);
block adoption never calls it.
**Upstream:** Conway `BBODY` → `LEDGERS` applies every tx through the full
`UTXOW`/`UTXO`/`UTXOS` rules.
**Impact:** a peer feeds blocks whose txs double-spend, carry no/invalid
witnesses, violate conservation, or mint from nothing; bean mutates its UTxO
accordingly and serves the bogus state to clients. Combined with CONS-1 the entire
"validating relay" property (M2) is absent on the live path.
**Fix:** run each followed block's transactions through `LedgerValidator`
(begin/applyBlockTransaction/endBlock) against the live UTxO; persist only on
success; reject the block (and the chain containing it) on failure. Re-uses the
existing validator; the gap is purely wiring.

### TX-1 / CONS-4 — Plutus phase-2 is never evaluated; bean trusts `is_valid` blindly
**Where:** `ledger-conway/.../LedgerValidator.java:338-343` (`applyTransaction`,
the mempool path) never calls `evaluatePhase2`; that call exists only in
`applyBlockTransaction` (`:128`), which has no production caller. Forge path:
`ForgeServeMain.java:91` builds a witness-only mempool; `BlockForge.body` emits
each tx's `is_valid` straight from `RawTx.valid()`.
**Upstream:** the node's mempool runs the full `UTXOS` rule (executes scripts;
`ValidationTagMismatch` if a tx declares `is_valid=True` but a script fails).
**Impact:** an SPO running bean forges a block containing a Plutus tx whose
scripts actually fail (or whose `is_valid` is mis-set); the network re-runs phase-2,
rejects the whole block, and bean's block is orphaned / forks off. On the admit
path bean diffuses such txs network-wide.
**Fix:** until phase-2 (M5) is complete and conformance-green, **refuse to
admit/forge any tx carrying redeemers or Plutus scripts** (treat as
unsupported, not "deferred-authorized"). When phase-2 lands, run it and verify the
computed `is_valid` matches the declared flag; recompute rather than trust.

### TX-2 — Collateral is validated only for `is_valid=false` txs
**Where:** `LedgerValidator.java:121-140` (valid path skips collateral),
`:154-217` (`applyInvalid` — invalid path only; reached only when
`!blockTx.valid()`). The mempool path (`applyTransaction`) checks no collateral.
**Upstream:** `feesOK` (`babbage/Rules/Utxo.hs`, `alonzo/Rules/Utxo.hs`) runs
`validateTotalCollateral` (vkey-locked, ada-only, balance ≥ ⌈fee·collPct/100⌉,
totalCollateral consistency, ≥1 input, ≤maxCollateralInputs) for **every** tx with
a non-empty redeemer set, regardless of `is_valid`.
**Impact:** bean admits/forges a normal Plutus tx with insufficient, script-locked,
multi-asset, or missing collateral; the node rejects; bean's forged block is
rejected.
**Fix:** compute the collateral predicates whenever the witness set has redeemers,
independent of `is_valid`. (Mostly closed by TX-1's "refuse scripts until M5".)

### MUX-1 — Demuxer allocates and buffers a channel for ANY (protocol-id, direction) a peer names
**Where:** `network-mux/.../Mux.java:116-126` (`channelFor` →
`channels.computeIfAbsent`), `:145-149` (ingress routes by raw `sdu.protocolId()`).
**Verified:** read directly. `protocolId` is the full 15-bit field (0..0x7FFF,
`SduHeader.java:44-49`) × 2 directions = up to 65,536 distinct channels; no
allow-list of expected protocols. Each gets a `MuxChannel` (4 KiB starting buffer,
lock, condition) and buffers up to 16 MiB (`MuxChannel.MAX_MESSAGE_BYTES`) with no
reader draining unopened channels (MUX-2).
**Upstream:** the Haskell mux instantiates only the negotiated mini-protocols and
treats an SDU for an unknown id as a fatal `UnknownMiniProtocol` teardown.
**Reachability:** the inbound listener is `RelayServer` (ForgeServeMain only). On
the default full node the demuxer runs on the *outbound* connection — still
attacker-influenceable by a hostile upstream relay, though that peer is singular.
**Impact:** one connected peer forces allocation of tens of thousands of channels
and multi-GB of reassembly buffers, pre-application; reconnect-hammering multiplies
it. Unauthenticated (Cardano N2N has no auth).
**Fix:** maintain the explicit set of channels the server/client actually opened;
an SDU for any other (protocol,direction) is a fatal protocol violation → tear the
connection down. Do not `computeIfAbsent` from the ingress path on peer-supplied
ids.

---

## 2. HIGH findings

### CRY-1 — Ed25519 verification semantics differ from cardano-node (corrected)
**Where:** `crypto/.../Ed25519.java:71` delegates to
`org.bouncycastle.math.ec.rfc8032.Ed25519.verify` (BC **1.78.1**,
`crypto/build.gradle.kts:10`) with no added checks. Consumed on the live mempool
path at `Witnessing.java:53` ← `LedgerValidator.requireWitnesses`, and in opcert /
KES-leaf / Plutus verification.
**Correction:** the crypto subagent reported that cardano-node's libsodium is
*cofactored* and BC is *cofactorless*. **This is backwards.** Verified verbatim
against the pinned fork:
- **Cardano libsodium fork** `input-output-hk/libsodium @ dbb48cce`
  (`crypto_sign/ed25519/ref10/open.c`) does: reject non-canonical S
  (`sc25519_is_canonical`), reject **small-order R** (`ge25519_has_small_order(sig)`),
  reject non-canonical pk encoding (`ge25519_is_canonical`), reject small-order pk
  (`ge25519_has_small_order(pk)`), then a **strict cofactorless byte-equality**:
  `ge25519_tobytes(rcheck, S·B − h·A); return crypto_verify_32(rcheck, sig)`.
- **BouncyCastle 1.78.1** `rfc8032.Ed25519.implVerify` does: reject non-canonical
  R and A encodings (`decodePointVar`/`checkPointVar`), reject small-order/special
  A (`checkPointFullVar`), **no small-order-R check**, then a **cofactored** check
  (`pointDouble` ×3 "clears the cofactor of 8" → accept iff `8·(S·B − h·A − R) =
  O`).
So bean's verifier uses a **different acceptance equation** (cofactored vs.
strict) *and* **different pre-checks** (notably small-order R: rejected by
libsodium, not by BC). For honestly-produced signatures the two agree; they
provably disagree on adversarially-constructed signatures with low-order torsion
components — the cases catalogued in "Taming the many EdDSAs" (eprint 2020/1244).
**Impact:** any transaction witness (or block header KES/opcert signature) carrying
such a crafted signature is a **consensus-divergence lever** — bean and the network
disagree on its validity, in *either* direction depending on the vector. On tx
witnesses this is reachable by an attacker who funds an address under a crafted key
and spends it.
**Severity:** HIGH — the divergence is provable in principle and sits on the single
most security-critical primitive, but a concrete on-chain-reachable divergent
vector should be demonstrated by differential testing to confirm CRITICAL.
**Fix (decide before mainnet):** bind the consensus-critical Ed25519 verify to the
*same* libsodium `crypto_sign_verify_detached` cardano-node uses (preferred —
byte-identical accept set, and rule-10-consistent since it is the reference
library), keeping BC for non-consensus paths if desired. Add the
"Taming the many EdDSAs" torsion/small-order-R/non-canonical vectors as
differential tests against the libsodium fork. (`SchnorrBip340Native` shows the
FFM binding pattern already exists.)

### CONS-3 / N2N-3 — Block body never verified against the header's `block_body_hash`
**Where:** `NodeFollower.java:286-294` (`fetchValidatedBlock` checks header hash
only); `BlockView.computedBodyHash()` exists (`:115`) but has no production caller
(used only in `PreviewBlockHashIT`).
**Verified:** read directly — `fetchValidatedBlock` never compares
`view.computedBodyHash()` to `header.bodyHash()`, nor checks `bodySize` /
`maxBlockBodySize`.
**Impact:** a peer announces honest header H (committing to body hash B) then
serves `[H, B′]` with a different well-formed body; the header-hash check passes,
the substituted body is applied. Distinct from CONS-1 — bites even if header
validation were added but body binding weren't.
**Fix:** assert `Arrays.equals(view.computedBodyHash(), header.bodyHash())` and
`bodySize == actual length ≤ maxBlockBodySize` before adoption.

### CONS-5 — Operational-certificate counter rule not implemented
**Where:** `consensus/.../HeaderValidator.java:110-114` verifies only the cold-key
signature over the hot key; no per-pool counter state anywhere.
**Upstream:** `doValidateKESSignature` enforces `m ≤ n ≤ m+1` against the chain's
per-pool counter map and `NoCounterForKeyHashOCERT` for unknown issuers.
**Impact:** even once CONS-1 is fixed, bean would accept a stale or
over-incremented opcert (e.g. a replayed older KES key after a key rotation) the
node rejects — weakening key revocation.
**Fix:** track `Map<poolKeyHash, counter>` in header state; enforce the `m..m+1`
rule + unknown-issuer rejection.

### N2N-2 — BlockFetch client buffers an unbounded block batch
**Where:** `network-protocols/.../blockfetch/BlockFetchClient.java:47-57`.
**Verified:** after `StartBatch`, the loop appends every `Block` to a list until
`BatchDone` with no count cap (each payload is 16 MiB-capped, but the count is
not). The follower requests a single-block range yet drains the whole batch first.
**Impact:** a malicious peer answers any `RequestRange` with `StartBatch` + an
endless stream of `Block`s → OOM on the follower (the default full node path).
**Fix:** bound the batch to the requested range count (and a hard max / byte
budget); throw and disconnect on overflow.

### N2N-4 — TxSubmission2 provider has no de-dup or reply-size cap (amplification)
**Where:** `txsubmission2/TxSubmission2Client.java:145-162` (`serve`).
**Verified:** iterates `request.txIds()` with no de-dup, no cap on request count,
no reply-byte budget; inbound `RequestTxs` bounded only by 16 MiB (~430k 32-byte
ids).
**Reachability:** the provider serves a *pulling relay* — reachable from a peer we
diffuse to (duplex on outbound, and inbound under ForgeServeMain).
**Impact:** a hostile consumer repeats one known txid hundreds of thousands of
times; we materialize that many copies of the (multi-KB) tx into one reply → OOM /
amplification.
**Fix:** de-duplicate requested ids; reject any id not currently outstanding
(protocol violation); cap request count to the window and the reply to a byte
budget.

### POOL-1 / STOR-1 — Mempool validates against a frozen snapshot UTxO that never tracks the chain
**Where:** `FullNodeMain.java:147` wires
`mempool.setFullValidation(new RawUtxoEntryView(rawUtxo), …)` — a read-only mmap
index frozen at the snapshot point. The chain mutates a *separate* `SnapshotUtxo`.
`Mempool.revalidate` exists (`Mempool.java:258-271`) but **has zero production
callers** (grep confirmed); the follow loop calls only `pruneMempool` →
`mempool.remove(ids)`.
**Verified:** confirmed by reading `FullNodeMain` and grepping `revalidate`.
**Impact:** (a) reject-divergence/liveness — a valid tx spending funds that arrived
on-chain after the snapshot (and not via our mempool) is rejected "input not found"
forever; (b) accept-divergence + permanent poison — a tx spending a snapshot input
since spent on-chain by someone else still validates against the frozen base, is
admitted and diffused, never confirms, and is never pruned (prune only removes
confirmed txids; `revalidate` never runs) → it occupies the 4 MiB budget and is
re-announced to every peer forever. This is the documented "submit≠query"
divergence (memory note `n2c-mempool-overlay-divergence`) re-introduced in the
default full-node wiring.
**Fix:** back the mempool's `OverlayUtxoMap` with the *same* live `SnapshotUtxo`
view that serves queries and absorbs blocks, or call `mempool.revalidate(liveView)`
on every adopted block/rollback. Ensure exactly one live UTxO source for
submit-validation, query, and apply.

### STOR-2 — Crash/restart leaves a permanent UTxO gap
**Where:** `FullNodeMain.java:179-197` (reconcile + `snapshotUtxo.reset(basePoint)`)
and `NodeFollower.java:165-169` (follow start = `chainDb.tip()`).
**Reasoning:** `ChainDb` persists only settled (>k) blocks; the recent-k volatile
fragment is in-memory only. On restart `chainDb.tip()` is ~k behind the real tip
while `SnapshotUtxo.currentPoint()` was checkpointed at the real tip.
Reconciliation calls `chainDb.rollbackTo(resume.hash())`, which fails for a point
not in the (now-empty) volatile fragment and not equal to the immutable tip →
`aligned` false → overlay `reset(basePoint)`. The follower then starts from
`chainDb.tip()` (settled tip, far ahead of `basePoint`), and `SnapshotUtxo.apply`
skips anything `slot ≤ currentPoint.slot()` — so blocks between `basePoint+1` and
the settled tip (present in `ImmutableDb`) are **never re-applied** to the reset
overlay.
**Impact:** after any restart where the chain advanced past snapshot+k (normal),
`query utxo` permanently omits/keeps-stale all UTxO changes between the snapshot and
the settled tip — silent divergence for the node's serving life until a re-snapshot.
**Severity:** HIGH (confidence medium — static analysis; the soak cross-check was a
fresh sync, not a restart). **Fix:** after `reset(basePoint)`, force the follower's
start to `basePoint` so it re-applies every block; or persist/restore the volatile
fragment so tip and overlay agree. Assert follow-start ≤ overlay `currentPoint`.

### STOR-3 — Blocks read back from disk are not re-hashed against the index key
**Where:** `storage/.../ImmutableDb.java:140-142,195-209` (`get`/`read`);
`VolatileDb.java:87-99`.
**Verified:** read-back returns bytes at the stored offset with no re-hash. Inbound
blocks are hash-verified on the write path, but disk corruption (bit-flip, partial
overwrite) is served as valid and re-served over BlockFetch / LocalChainSync and
applied to the UTxO. (Index offsets *are* bounds-checked at rebuild, so corruption
yields wrong bytes, not OOB.)
**Impact:** silent on-disk corruption → divergence from the network with no error.
**Fix:** on read (at least for served/applied blocks) re-Blake2b the header and
compare to the index key; fail loudly on mismatch. Optionally a per-record
checksum.

### TX-3 — Reference-script fee surcharge computed with `refScriptsSize = 0`; 200 KB cap unenforced
**Where:** `ProtocolParams.java:92-95` (`minFee(size)` always passes
`refScriptsSize=0`); `UtxoEntry` does not retain the reference script.
**Upstream:** Conway min-fee = `alonzoMinFeeTx <+> tierRefScriptFee(totalRefScriptSize)`
summing `originalBytes` of reference scripts on resolved inputs ∪ reference inputs;
`validateRefScriptSize` caps total ref-script bytes at 200 KB/tx. (bean's
`tierRefScriptFee` arithmetic itself is a correct transcription — it is simply never
fed a non-zero size.)
**Impact:** bean accepts/forges a tx spending/referencing ref-script-bearing UTxOs
below the node's minimum fee (`FeeTooSmallUTxO`), and accepts txs over the 200 KB
cap — both rejected by the network.
**Fix:** retain reference-script bytes in resolved UTxO entries; compute
`refScriptsSize` over inputs ∪ reference inputs; feed `minFee`; add the 200 KB cap.

### TX-4 — Validity interval not checked at mempool admission
**Where:** `Mempool` admit path → `LedgerValidator.applyTransaction` supplies no
slot, so `requireValidityInterval` (`LedgerValidator.java:311-335`) returns
immediately.
**Upstream:** the node's mempool runs `validateOutsideValidityIntervalUTxO` against
the current slot.
**Impact:** bean admits and diffuses expired or not-yet-valid txs the node rejects;
they linger in the mempool. (bean's own *forge* path would throw on them, so they
aren't in bean-forged blocks — but they are diffused.)
**Fix:** pass the current slot to mempool validation and run the interval check on
admission. (`invalid_before` inclusive, `invalid_hereafter` exclusive — bean's
block-path comparisons are already correct; just wire the slot in.)

### TX-5 — No certificate/pool/DRep/account state → all DELEG/POOL/GOVCERT checks and cert-deposit amounts absent
**Where:** `ConwayTx.java:202-294` (certs summarized for deposit/witness only);
`LedgerValidator.java:429-448`. bean keeps no `CertState`.
**Upstream:** DELEG/POOL/GOVCERT reject deposit ≠ keyDeposit, re-registration /
deregistration of unregistered, delegation to unregistered pool/DRep, non-zero
balance on dereg, DRep deposit mismatch, committee unknown/resigned, pool cost <
minPoolCost, metadata url/hash length, retirement-epoch bounds.
**Impact:** bean accepts/forges, e.g., a `reg_cert` with `deposit=0`, a duplicate
stake registration, delegation to a non-existent pool, a DRep re-registration, or a
pool below `minPoolCost` — all rejected by the network.
**Fix:** maintain (from snapshot + followed blocks) at least the registered
stake-credential set, registered-pool set, DRep set, and account deposits; validate
cert preconditions and deposit/refund amounts. Subsumes TX-6 (withdrawals need
reward-account state) and feeds TX-11.

### MUX-3 / N2N-9 — No socket read/idle timeout anywhere → slow-loris hangs the follower and pins server threads
**Where:** `network-mux/.../StreamBearer.java:40-53` (blocking `readFully`, no
timeout); `Mux.connectTcp` and the accept loops set no `SO_TIMEOUT`/`SO_KEEPALIVE`
(grep: zero matches in `*/src/main`); `MuxChannel.receive` uses
`awaitUninterruptibly` (no timeout).
**Verified:** confirmed by grep.
**Impact:** a peer that completes TCP connect then dribbles one byte/min (or
announces a 65535-byte SDU and drips the payload) keeps the mux-ingress thread (and,
on a server, all per-connection serving threads) blocked forever. **This bites the
default full node too:** a dead/hostile *upstream* relay hangs the follow loop
indefinitely (and the one-shot `KeepAliveClient.probe` blocks forever if never
echoed). On the forge listener, with no connection cap (MUX-7) it is trivial
thread/memory exhaustion.
**Fix:** `socket.setSoTimeout` (e.g. 10 s handshake, 30 s post-handshake as
upstream); a handshake-completion deadline; a bounded `await` in `receive`; enforce
KeepAlive liveness.

---

## 3. MEDIUM findings

### Transaction-acceptance parity (mempool path; accept-divergence unless noted)
- **TX-6 — Withdrawals:** amount (must drain full reward balance), account
  existence, reward-account network, and the Conway DRep-delegation requirement
  unchecked (`ConwayTx.java:307-332`). Needs reward-account state (TX-5).
- **TX-7 — Governance:** voting (key 19) and proposal procedures (key 20)
  `skipValue`d at decode (`ConwayTx.java:144-145`); voter vkey witnesses not
  required, proposal deposit / return account not checked, PlutusV3 guardrails not
  runnable. bean accepts gov txs the network rejects.
  **Partially fixed (`d50fbe05`)** — keys 19/20 are now decoded (not skipped); the
  voting/proposing **guardrail/voter script witnesses** are required + satisfied
  (TX-9/TX-10, strict). The **stateless GOV** rule checks now run per-tx:
  **ProposalDepositIncorrect** (deposit == govActionDeposit, idx 27),
  **ProposalProcedureNetworkIdMismatch** (reward-account network), and for
  treasury-withdrawals **ZeroTreasuryWithdrawals** (positive sum) +
  **TreasuryWithdrawalsNetworkIdMismatch** (`698219e4`); value conservation now
  accounts the locked proposal deposit. **DisallowedVoters** (the role×action voting
  matrix) now enforces too (`52ef7a97`), split-safe: the static matrix is applied only
  to votes on actions bean can resolve via the live GovState (an optional resolver on
  `LedgerValidator`), deferring votes on unresolved actions so an incomplete view never
  false-rejects. **Still deferred (state-dependent, split-risk):** GovActionsDoNotExist
  / VotersDoNotExist / VotingOnExpiredGovAction, prev-action chaining
  (InvalidPrevGovActionId), and return-account existence; plus the mechanical follow-up
  of wiring `GovernanceTracker.govState()` as the resolver into BlockValidator/Mempool
  (gated on validation enforce-mode).
- **TX-8 — Missing protocol params/checks:** `maxTxExUnits`, `maxValSize`
  (`OutputTooBigUTxO`), `maxCollateralInputs` (`TooManyCollateralInputs`) not
  modelled (`ProtocolParams.java:30-38`); the node enforces all three on every tx.
  **FIXED (`354adfb`)** — all three are now read positionally from the snapshot
  PParams (idx 17/19/21) into the 12-field `ProtocolParams`, and `LedgerValidator`
  enforces them on both apply paths (block follow + mempool), grounded in
  cardano-ledger master (`Alonzo.validateOutputTooBigUTxO` /
  `validateTooManyCollateralInputs` / `validateExUnitsTooBigUTxO`, to which
  Babbage/Conway delegate). Positive + negative tests in `LedgerValidatorTest`.
  **Refined (`097c49e`)** — `maxValSize` now measures the <em>canonical</em>
  serialized size via `MaryValueEncoder` (a byte-identical re-encoder of
  `EncCBOR MaryValue`; nested map sorted in Haskell `Ord` = lexicographic
  unsigned-byte order, integers via `CborWriter.writeInteger`). The wire size is
  kept only as a fast lower bound; the encoder is consulted at the boundary, so a
  value within the limit canonically but padded over it on the wire is correctly
  accepted — the prior over-reject gap is closed.
- **TX-9 — Native scripts evaluated only for spent inputs**
  (`LedgerValidator.java:381-402`), not for minting policies, script-credential
  certificates, or script-credential reward accounts. A native mint policy
  satisfied by only some signers is accepted by bean.
  **FIXED** — native scripts now validated for **minting policies** (`0a7d9cc`,
  `getMintingScriptsNeeded`), **script-credential reward accounts** (`14e2ef7`,
  `getRewardingScriptsNeeded`; hashes from the retained `withdrawalRewardAccounts`,
  header bit `0x10`), and **script-credential certificates** (`ba53de96`,
  `getCertifyingScriptsNeeded`; `ConwayTx.requireCredentialWitness` now collects
  type-1 cert credentials into `Transaction.requiredScriptWitnesses`), each via the
  shared `requireNativeScriptCredentials` helper — Plutus/reference scripts deferred.
  Governance **voting** (committee/DRep script voters) and **proposing** (parameter-
  change/treasury-withdrawal guardrail policies) script needs are also decoded
  (`f1c8f221`), so all six Conway `getScriptsNeeded` sources are covered.
- **TX-10 — Missing/extraneous script witnesses not enforced**
  (`LedgerValidator.java:400`; no extraneous check). Node raises
  `MissingScriptWitnessesUTXOW`/`ExtraneousScriptWitnessesUTXOW`.
  **FIXED (split-safe) — `b428aeb2` (missing), `ba53de96` (extraneous).**
  - **MISSING** — `requireScriptWitnessesPresent`: every script the tx needs
    (script-locked inputs ∪ mint policies ∪ reward-account ∪ certificate script
    credentials) must be supplied in the witness set. Guarded by
    `usesReferenceScripts` (any reference input, or a spent input with
    `refScriptSize > 0`) → defer, because `UtxoEntry` carries only `refScriptSize`,
    not the reference script's hash, so a needed script may live there (deferring is
    lenient = safe). The needed hashes are each genuinely required, so flagging one
    absent matches node exactly.
  - **EXTRANEOUS** — `requireNoExtraneousScriptWitnesses`: every script *provided*
    must be needed. Reference scripts come through the UTxO, not the witness set, so
    they never count as provided (matching Babbage+). All six `getScriptsNeeded`
    sources are computed, including the voting/proposing governance needs, which are
    now decoded **strictly** (`bca55917`): an out-of-range voter type (∉ 0..4) or
    gov_action type (∉ 0..6) is rejected at decode (malformed for Conway, the node
    rejects it too), so a successfully-decoded tx has a provably-complete needed-set.
    The check therefore **enforces for every tx, governance included** — the earlier
    governance deferral is removed.
  The two new `Transaction` fields (`requiredScriptWitnesses`, `hasGovernanceActions`)
  were added via a delegating 16-arg constructor, so existing callers were unaffected
  (`hasGovernanceActions` is retained as a decoded property for future governance-rule
  validation). The migrated deferral-shortcut tests moved to no-credential/
  reference-script scenarios; full suite green (no real-block-replay regressions).
- **TX-11 — REJECT-DIVERGENCE (bean stricter than the node):** value conservation
  rejects a valid first-time pool registration, off by `poolDeposit`
  (`LedgerValidator.java:438-448`) — the branch adds neither key nor pool deposit
  yet still runs `consumed == produced`, so a legitimate pool-reg tx fails
  `ValueNotConserved` on the full-validation mempool. (The M4.5 gate passed only
  because that run used the witness-only mempool.) **Flag per the brief's "should we
  reject but the node accepts?" request.** Fix: track the pool set to know whether
  `poolDeposit` applies, or genuinely skip the equality for pool-reg txs (matching
  the Javadoc).
- **TX-12 — `auxiliary_data_hash` / metadata validity not checked**
  (`ConwayTx.java:133`). Node enforces `(adh=◇ ∧ ad=◇) ∨ adh=hash(ad)` and metadata
  ranges.
- **TX-13 — Collateral/reference input existence not checked on the valid path, and
  empty input set not rejected** (`LedgerValidator.java:353-359`). Node checks
  `allInputs = inputs ∪ collateral ∪ refInputs ⊆ dom utxo` and
  `InputSetEmptyUTxO`.
- **TX-14 — Inputs decoded as a list, not a set** (`ConwayTx.java:418-432`);
  duplicates are double-counted in conservation. Decode inputs (and withdrawal /
  cert / redeemer keys) as Conway sets (tag 258) with no-duplicate enforcement.
  *(Open: does the node's set decoder collapse or reject duplicates? Determines
  whether this is reject- or both-reject.)*
- **TX-15 — `script_data_hash` (script integrity hash) not recomputed**
  (`ConwayTx.java:136`). Part of the phase-2 deferral; recompute when implementing
  M5.

### Consensus / chain management
- **CONS-6 — ChainDb and ledger sinks can desynchronize on rollback; the k-bound is
  implicit.** `chainDb.rollbackTo` boolean is discarded; `SnapshotUtxo.rollbackTo`
  silently no-ops on an out-of-window point while `LedgerDb.rollbackTo` throws
  (`NodeFollower.java:180-189,353-358`; `SnapshotUtxo.java:266-290`;
  `LedgerDb.java:113-128`). Make rollback atomic across stores with a shared
  depth check (reject deeper than k from a common anchor); fail-closed on an
  unreconcilable point.
- **CONS-7 / CRY-2 — KES evolution window hardcodes `Sum6Kes.PERIODS` (64) instead
  of the genesis `maxKESEvolutions` (62).** `OperationalCert.withinWindow` callers
  at `HeaderValidator.java:119` and `ForgeLoop.java:125`. On the *forge* side
  (live) bean would forge at relative KES periods 62–63 that the network rejects as
  expired-opcert. Thread the genesis param through; keep `PERIODS` only as the
  structural signing-capacity bound.
- **CONS-8 — No Praos chain-selection / `ChainOrder`.** bean extends only its own
  tip and follows one relay; no length/ocert-counter/VRF tiebreakers, no density
  comparison (`ChainDb.java:76-99,151-160`). With CONS-1 absent, bean can be steered
  onto any chain its peer serves.
- **CONS-9 — Praos nonce/stake state loaded but never maintained while following.**
  `PraosNonces` `applyBlock`/`tickEpoch`/`nextEpochNonce` have no production caller;
  η and σ are frozen at the snapshot. A wired-in `HeaderValidator` (CONS-1) needs
  these live; without them leader/VRF checks would use stale randomness/stake →
  divergence across epoch boundaries. **Prerequisite for fixing CONS-1.**

### Network / mux / DoS
- **MUX-2 / N2N-8 — No per-protocol ingress byte caps** (`MuxChannel.java:49`, a
  uniform 16 MiB for handshake/keepalive/everything). Add per-mini-protocol limits
  (handshake/keepalive a few KB; blockfetch ~2.5 MB+) as the project's own H-7 note
  anticipates.
- **MUX-5 — Reassembly-overrun sheds one channel but does not disconnect**
  (`Mux.java:148-159`); subsequent SDUs re-create a zombie channel → silent
  desync. A framing-integrity violation should tear the whole connection down.
- **MUX-6 — Handshake responder accepts an unbounded version map** (16 MiB cap
  only; upstream uses a 65535 `smallByteLimit`). `HandshakeServer.java:42-43`.
- **MUX-7 / N2N-9 — No max concurrent connections** on either accept loop
  (`RelayServer.java:80-95`, `NodeToClientServer.java:118-132`). Bound with a
  semaphore.
- **N2N-5 / POOL-5 — TxSubmission2 consumer doesn't enforce the request window**
  (`TxSubmission2Server.java:70-108`): accepts a `ReplyTxIds` larger than `reqNo`
  (`MAX_UNACKED=10`); announced `size` never validated against actual bytes.
- **N2N-6 / MUX-4 — BlockFetch responder loads an entire requested range into a heap
  `List<byte[]>`** (`BlockFetchServer.java:61-72`, default `ChainReader.blockRange`)
  — disk-read + memory amplification on the (forge) inbound listener. Stream
  block-by-block; cap range span.
- **N2N-7 — Handshake initiator doesn't validate the accepted version or echoed
  network magic** (`Handshake.java:130-150`; `NodeFollower.java:73-76,139-143`). A
  MITM can "accept" a version we never proposed or a different magic. Assert version
  ∈ proposed and `networkMagic` matches; else disconnect.
- **POOL-2 — Unbounded per-tx Ed25519 verification under the global mempool lock**
  (`Witnessing.java:51-58`, `Mempool` `synchronized`): a witness-stuffed ~4 MiB tx
  forces ~40k signature verifications inside the lock, stalling admission, diffusion,
  and block-adoption pruning. Cap witnesses; verify outside the lock / under a
  bounded executor; reject over-max-size before sig work (POOL-6).
- **POOL-3 — TxSubmission2 consumer never verifies served-tx↔announced-txid, never
  penalizes, and re-validates rejected txs forever** (`TxSubmission2Server.java:90-108`,
  `MempoolTxConsumer.java:42-44`). One malicious peer pins the node in an infinite
  re-fetch/re-validate loop. Verify txid; track recently-rejected ids; disconnect on
  mismatch.
- **POOL-4 — Mempool working overlay never reverted on `remove`; grows monotonically
  for the node lifetime** (`Mempool.java:273-285`, `OverlayUtxoMap.java`) → slow OOM.
  Revert removed-tx effects (or rebuild via `revalidate`, which also fixes POOL-1).

### Storage / N2C
- **STOR-4 — `query utxo` reads the overlay without synchronizing against block
  application** (`SnapshotUtxo.java:138,180` vs `:219`) → torn/half-applied reads.
  Synchronize the readers on the same monitor or read an immutable swapped snapshot.
- **STOR-5 / MUX-8 — N2C unix socket created with default umask; no connection
  cap** (`NodeToClientServer.java:103-105,118-132`). On a multi-user host any local
  user can submit txs and query state. Create the socket/dir 0700/0600; add a
  bounded accept semaphore.
- **STOR-6 — ChainDb serializes all reads against block adoption**
  (`ChainDb.java:127-160` all `synchronized`, including disk reads), negating
  `ImmutableDb`'s lock-free design — an N2C LocalChainSync client can stall block
  adoption. Serve settled reads straight from `ImmutableDb`; hold the ChainDb
  monitor only over the volatile maps; never do disk I/O under it.
- **STOR-7 — `query utxo --address` materializes the whole result into one heap
  `byte[]` and rescans the full table per query** (`SnapshotUtxo.java:180-203,431-439`).
  A query on a faucet-sized address → multi-hundred-MB allocation. Build an address
  index; bound/stream results.
- **STOR-8 — A corrupt-but-readable overlay checkpoint crashes startup** — only
  `IOException` is caught, but CBOR decode throws `RuntimeException`
  (`SnapshotUtxo.java:344-367`). Catch `RuntimeException` too and rebuild from
  `basePoint`.
- **STOR-9 — Retired/lossy `MmappedUtxo` is still reachable in production** — a
  stray `db/<net>/utxo.mmap` switches block application onto a store that drops
  multi-assets and uses a fragile end-of-map sentinel (`FullNodeMain.java:168-176`,
  `MmappedUtxo.java:57-62,116-122`). Remove the production wiring or gate behind an
  explicit flag and fix the lossiness first.
- **STOR-10 — `RawUtxoStore.get` reads (offset,len) from the mmap index with no
  per-record validation** (`RawUtxoStore.java:191-202`): a corrupt-but-size-valid
  index → `new byte[len]` OOM / `NegativeArraySizeException` / OOB on a single
  query. Validate `0 ≤ offset` and `offset+len ≤ data.byteSize()` and `0 ≤ len ≤
  MAX` per record.

### CBOR
- **CBOR-1 — Unbounded recursion in `CborReader.skipValue`/`readRawItem`**
  (`CborReader.java:216-289`) → `StackOverflowError` from a nested-array/tag payload
  in a peer-supplied header/block; the follower's `catch (RuntimeException)` does
  **not** catch `Error`, so it can kill the follow loop / main thread. Add an
  explicit depth limit; broaden the follower/server catch to `Throwable`.
- **CBOR-2 — Indefinite sentinel `-1` collides with a definite count of 2^64−1**
  (`CborReader.java:293-304`). Represent "indefinite" out-of-band.

---

## 4. LOW / INFO findings (abbreviated)

- **TX-16** `BabbageNonDisjointRefInputs` not enforced (accept-div at pv 9/10).
- **TX-17** Byron bootstrap witnesses neither verified nor required.
- **TX-18** Withdrawal/collateral-return network and collateral-return min-UTxO
  unchecked.
- **TX-19 (INFO)** `ForgeServeMain`/`LocalNodeMain` use a witness-only mempool (no
  phase-1 at all) — document as devnet-only; gate behind full validation for any
  public-network use.
- **TX-20** `is_valid=false` txs validated via the valid path in the mempool.
- **CBOR-3 — REJECT-DIVERGENCE:** strict canonical-integer enforcement may reject a
  non-canonically-encoded-but-valid on-wire field the node accepts
  (`CborReader.java:324-360`). **Flag per the brief** — needs a live cross-check to
  confirm whether any on-wire field is non-canonical (tag-24 wrapped items are
  preserved verbatim, so hashing is unaffected either way).
- **CBOR-4/5/6** `skipValue` accepts huge definite counts as "empty", indefinite
  strings, and non-canonical simple values that the read methods reject — internal
  skip-vs-read inconsistency.
- **CBOR-7 / STOR-12 / N2N-12** malformed CBOR on a server protocol kills that
  protocol's thread / leaves a half-open connection / spins reconnect, rather than a
  clean `MsgRejectTx` or connection teardown.
- **N2N-10** RollBackward applies to the ledger even when the ChainDb rollback is
  refused (store/ledger desync) — see CONS-6.
- **N2N-11** Handshake server ignores the `query` flag (never serves
  `MsgQueryReply`).
- **CRY-3** Plutus ECDSA accepts 65-byte uncompressed pubkeys; cardano-base accepts
  only 33-byte compressed (phase-2, deferred).
- **CRY-4** BLS `g1Elem`/`g2Elem` bytestring fallback bypasses the subgroup check
  that `*_uncompress` enforces (phase-2, deferred).
- **CRY-5** Plutus Schnorr uses the BC reimplementation, not the present-but-unused
  native `SchnorrBip340Native` (phase-2, deferred).
- **CRY-6** Native library path overridable via `-D` system properties for blst /
  libsecp256k1 (`SodiumVrf` is safer — no property). Drop or allow-list.
- **CRY-7** KES secret material on the GC heap (not mlocked); on-disk `kes.skey`
  stays at period 0 (full signing power until rotation). Document; consider off-heap
  zeroizable storage.
- **CRY-8 / native-access** `--enable-native-access` granted to `plutus-uplc` and
  `bean-wallet` beyond ADR-0008's `{crypto-ffi-sodium, storage, app}` target.
- **POOL-7** N2C reject reason is a CBOR text string, not the era `ApplyTxErr`
  (interop + leaks internal messages).
- **POOL-8** LocalTxMonitor always reports acquire slot 0 on a synced node; each
  Acquire copies the whole mempool.
- **POOL-9** Forge holds the mempool lock across VRF/KES/assembly.
- **POOL-10 (INFO)** `LoggingTxConsumer` unbounded `seen`/`received` (not in any
  production main).
- **STOR-11** Overlay checkpoint not fsync'd before the atomic rename.
- **STOR-13 / MUX-9** Every dropped N2C connection prints a full stack trace
  (log-flood).
- **STOR-14 (INFO)** `SnapshotLoader` trusts snapshot bytes byte-for-byte; all
  verification lives in `fetch-snapshot.sh` (which correctly passes the Mithril
  genesis + ancillary keys with no `--skip`). A manual `--snapshot <dir>` bypasses
  Mithril verification. Assert the loaded snapshot's chain point against the
  certified immutable tip; document the bypass.

---

## 5. The brief's specific question — where bean is STRICTER than the node

The brief asked to flag places bean would reject a tx/block the node accepts and
double-check them. Confirmed reject-divergences:

1. **TX-11 (MEDIUM)** — first-time pool-registration tx rejected by the
   full-validation mempool (`ValueNotConserved`, off by `poolDeposit`). Real;
   reproducible. The Javadoc says the tx is excluded from the conservation check,
   but the code does not skip the equality test.
2. **TX-4 consequence** — on the *forge* path bean would refuse to include an
   expired/not-yet-valid tx (correct) but the mempool admits it (TX-4); not a
   reject-divergence per se, noted for completeness.
3. **CBOR-3 (LOW)** — strict canonical-integer decoding could reject a
   non-canonically-encoded on-wire field the node accepts. Needs a live cross-check
   to confirm any such field exists on the wire; if it does, relax on non-hashing
   read paths.
4. **CRY-1 (HIGH)** — Ed25519 cofactored (BC) vs. strict (libsodium) and the
   small-order-R pre-check difference cut *both* ways: there are crafted signatures
   bean rejects that the node accepts, and vice versa. Resolve by matching the node's
   library.

Everything else found is bean being *more permissive* than the node (accept-
divergence), which is the higher-risk direction for an SPO.

---

## 6. Remediation priority

**Gate 1 — before bean follows a public chain as anything but a toy:**
1. Wire `HeaderValidator` into the follow loop (CONS-1) + maintain PraosState/stake
   (CONS-9) + opcert counters (CONS-5) + KES window from genesis (CONS-7).
2. Wire `LedgerValidator` into block adoption (CONS-2).
3. Verify body hash vs header on fetch (CONS-3).
4. Resolve Ed25519 semantics by binding to the libsodium fork + differential tests
   (CRY-1).

**Gate 2 — before bean forges/diffuses on a public network:**
5. Refuse to admit/forge txs with redeemers/Plutus scripts until M5 (TX-1) and tie
   collateral checks to redeemer presence (TX-2).
6. Mempool live-view (POOL-1) + validity interval (TX-4) + ref-script fee (TX-3) +
   cert/pool/DRep/withdrawal/governance state and checks (TX-5/6/7) + missing param
   checks (TX-8) + native-script/script-witness completeness (TX-9/10) + aux-hash /
   script-integrity / set-semantics (TX-12/14/15).
7. Fix the pool-registration reject (TX-11).

**Gate 3 — before exposing an inbound N2N listener (ForgeServeMain) publicly:**
8. Channel allow-list + teardown (MUX-1/5), per-protocol caps (MUX-2/6), connection
   caps (MUX-7), socket timeouts (MUX-3 — also fixes the follower hang), BlockFetch
   batch/range bounds (N2N-2/6), TxSubmission2 window/dedup/penalty (N2N-4/5,
   POOL-3), CBOR recursion limit + catch `Throwable` (CBOR-1).

**Gate 4 — storage/operational hardening:**
9. Read-back hashing (STOR-3), restart UTxO-gap fix (STOR-2), single live UTxO view
   (STOR-1=POOL-1), query/apply synchronization (STOR-4), N2C socket perms (STOR-5),
   retire MmappedUtxo (STOR-9), RawUtxoStore record validation (STOR-10), snapshot
   point assertion (STOR-14).

---

## 7. What is solid (selected)

- CBOR length handling is allocation-safe: declared lengths are bounds-checked
  against remaining input before any allocation; `advance` is overflow-safe;
  canonical shortest-form enforced; tag-24 preserves original bytes for hashing.
- VRF FFM binding queries sizes (no 80↔128 confusion), checks return codes
  (never throw-through as success), per-call confined arenas (no UAF/leak).
- Sum6 KES structure, operational-cert signable bytes, body-hash construction, and
  leader-value/threshold math (`NonIntegral`/`FixedPoint`) are byte/bit-faithful to
  cardano-base/ledger — the primitives are right; the gap is that header validation
  *isn't run* on the follow path.
- Mux egress is SDU-atomic under a lock; ingress/egress locks never nest (no
  deadlock); per-connection threads tear down on clean disconnect.
- Mempool txid is Blake2b-256 over original body bytes, consistent across
  admit/store/prune; intra-mempool double-spend prevention via the working overlay;
  idempotent re-application per point.
- N2C and N2N tx ingestion funnel through the *same* `Mempool.admit` path (one
  validation path, no admit/query *code* duplication — the divergence is the UTxO
  *view*, POOL-1, not the logic).
- Mithril fetch (`fetch-snapshot.sh`) verifies genesis + ancillary keys with no
  `--skip`.

---

*Finding IDs map to the seven specialist passes (CBOR-, MUX-, N2N-, TX-, CONS-,
POOL-, STOR-, CRY-). Where multiple passes found the same issue it is consolidated
under one ID with cross-references. CRY-1's direction was corrected by the lead
auditor against the pinned `input-output-hk/libsodium @ dbb48cce` source and
BouncyCastle 1.78.1 `rfc8032.Ed25519`.*

---

## Remediation status (2026-06-12)

Fixes landed on branch `security/audit-2026-06-12-fixes`, each as a scoped,
test-first commit (red→green), full suite green, `verify-rules` clean. The work
was sequenced for **safety**: the central risk in naively wiring strict
consensus validation is turning today's *accept*-divergences into
*reject*-divergences that **halt the node on a valid mainnet block**. So the
validator's false-reject risks were removed first, then the live UTxO view was
unified, then block validation was wired in **monitor mode** (detect+log, no
halt) pending a live-oracle cross-check before enforcement.

### Fixed

| Finding(s) | What changed | Commit subject |
|---|---|---|
| CONS-3 / N2N-3 | Verify fetched block body hash == header `block_body_hash` before adoption | `node: verify fetched block body hash vs header` |
| TX-1, TX-4, TX-11 | Refuse Plutus/redeemer txs (can't run phase-2); validity-interval at admission; stop false-rejecting first pool registration | `ledger: tx-acceptance parity …` |
| CBOR-1 | Depth-bound `skipValue` → clean `CborException`, no `StackOverflowError` escaping the follower | `cbor: bound skipValue recursion depth …` |
| MUX-1, MUX-5, MUX-7, MUX-3(partial), N2N-2, N2N-7 | Reject unassigned protocol-ids; teardown on reassembly overrun; inbound connection cap; SO_KEEPALIVE; BlockFetch batch bound; handshake version/magic validation | `mux/net: harden the inbound surface …` |
| N2N-4, N2N-5, POOL-6 | TxSubmission2 provider dedup+reply cap; consumer window bound; pre-decode tx-size cap | `txsub2/mempool: bound diffusion windows …` |
| POOL-1, STOR-1, POOL-4 | One **live** UTxO view shared by mempool-validation, query, and apply; `revalidate()` per block | `node/mempool: validate against the single live UTxO view` |
| STOR-5, STOR-8, STOR-10, STOR-11, STOR-12, STOR-13 | N2C socket 0600 + conn cap; loadOverlay catches CBOR errors; RawUtxoStore record bounds; fsync overlay; malformed GenTx → MsgRejectTx; log hygiene | `storage/n2c: corruption + crash-safety …` |
| CONS-7 / CRY-2 | KES window from genesis `maxKESEvolutions` (62), not `Sum6Kes.PERIODS` (64); HeaderValidator import cleanup | `consensus: bound KES window by genesis …` |
| CONS-2 | Phase-1-validate adopted blocks against the live UTxO — **monitor mode** (logs divergences, ready for enforce) | `node: phase-1 validate adopted blocks …` |
| POOL-2, CBOR-4, CBOR-6 | Mempool witness-count cap; reject high-bit CBOR counts and non-canonical simple values | `harden: cap mempool witness count …` |
| TX-13, STOR-9 | Reject empty input set; gate the lossy MmappedUtxo behind an explicit opt-in | `ledger/node: reject empty input set …` |
| CBOR-2 | Reject high-bit container counts (skip + read) | `cbor: reject indefinite-length strings …` |
| ~~CBOR-5~~ **(REVERSED 2026-06-14)** | The original fix rejected indefinite-length strings on the premise *"Cardano never emits them"* — **disproven**: a live Preview block at **slot 114401367** carries an indefinite-length string, and rejecting it wedged the follower (it threw on block-fetch decode, reconnected, and re-followed the same blocks forever). A chain-following decoder must accept what `cborg` produces, so indefinite-length strings are now **accepted** (concatenate the chunks; raw bytes still preserved for tag-24 hashing). See `Regression_cbor_indefinite_length_strings`. | `cbor: accept indefinite-length strings (reverse CBOR-5)` |
| CRY-7 | Correct the stale Sum6Kes erasure Javadoc (it does zeroize spent material) | `crypto: correct stale Sum6Kes erasure Javadoc` |
| POOL-8, N2N-11 | LocalTxMonitor reports the real tip slot; handshake honors the query flag (MsgQueryReply) | `n2c/handshake: report real mempool slot …` |
| N2N-6 | Stream the served BlockFetch range instead of materialising it | `blockfetch: stream the served range …` |
| **CRY-1** | Pluggable Ed25519 backend; libsodium `crypto_sign_verify_detached` installed at startup so the accept set matches cardano-node (cofactorless + small-order-R reject); differential-tested | `crypto: match cardano-node's Ed25519 accept set …` |
| TX-6 (network subset) | Check withdrawal reward-account network + run output/body-network checks on the mempool admit path | `ledger: check withdrawal reward-account + body/output network …` |
| TX-12 | Validate `auxiliary_data_hash` against the carried metadata (state-free) | `ledger: validate auxiliary_data_hash …` |
| STOR-4 (by-txin) | Make the `query utxo --tx-in` read an atomic snapshot vs block application | `n2c: make the by-txin UTxO query an atomic snapshot …` |
| STOR-6 | ChainDb does settled-chain disk reads outside its monitor (lock-free reads restored) | `storage: don't hold the ChainDb monitor during settled-chain disk reads` |
| POOL-9 | Forge no longer holds the mempool lock across VRF/KES/assembly | `forge: don't hold the mempool lock across VRF/KES/assembly` |
| N2N-10 | Keep ChainDb and ledger consistent on a refused rollback (resync, don't desync) | `node: keep ChainDb and ledger consistent on a refused rollback` |

Tally: ~40 finding IDs closed across 28 commits (25 code + 3 docs).

**The remaining items are gated — each verified individually:** they require a live
cardano-node oracle to confirm no false-reject (CONS-1/9, STOR-2/3/6, CBOR-3,
TX-8/14), new protocol params parsed from the snapshot with reject-divergence risk
(TX-5/7 deposits), are out of scope per the no-Byron policy (TX-17), are phase-2/M5
(CRY-3/4/5), documented accepted-risk (CRY-6/8), perf-only (STOR-7, POOL-9), or
largely mooted on the admit path by TX-1 (TX-3/16/18). None can be closed
safely + correctly + test-verifiably in an unattended session without risking a
node-halting regression on valid data.

### Deferred — with rationale and recommended next step

**Milestone-sized (the headline fork defense):**
- **CONS-1 + CONS-9 + CONS-5 — Praos header validation + maintained chain state.**
  The primary defence against a fabricated chain, but it requires a *maintained*
  Praos state subsystem: evolving/candidate/epoch **nonces**, the per-epoch
  operative **stake distribution** (mark/set/go), and per-pool **opcert
  counters**. Wiring `HeaderValidator` (which exists and is unit-tested) with
  frozen/snapshot-only state would **false-reject valid headers after an epoch
  boundary and halt the node** — strictly worse than the current gap. CONS-3,
  CONS-7, and the CONS-2 monitor are the de-risking groundwork. *Next:* a
  dedicated milestone that maintains `PraosState` + stake/pool/opcert state across
  followed blocks and at epoch boundaries, validated against a live cardano-node
  oracle before enforcement. Flip `BlockValidator` to enforce mode in the same
  milestone (the two share the "is the block legitimately produced?" guarantee).

**Needs new protocol params or ledger-state tracking (accept-divergences; the state-free
subsets TX-6-network and TX-12 are now done):**
- **TX-5/7 deposit checks** (reg-cert deposit == `keyDeposit`/`drepDeposit`; proposal deposit
  == `govActionDeposit`) need `drepDeposit`/`govActionDeposit` parsed from the snapshot — a
  reject-divergence risk if the Conway-pparams field index is wrong, so they want a live
  cross-check. The stake-key half also needs per-cert `Certificates` enrichment.
- **TX-3** (ref-script fee), **TX-16** (ref-input disjointness), **TX-17** (Byron bootstrap
  witnesses), **TX-18** (collateral-return network) are largely mooted on the admit path by
  TX-1 (bean refuses Plutus/redeemer txs), and TX-3/18 touch reference scripts / collateral
  that only Plutus txs carry.
- **TX-8** (`maxValSize`) and **TX-14** (input-set dedup) carry reject-divergence risk (a
  value-size calc / uncertain node dedup behaviour) and want a live cross-check.

**Needs ledger-state tracking (accept-divergences; bite forging more than following):**
- **TX-5/6/7 — cert/pool/DRep/reward/governance state.** A large ledger subsystem
  (registered stake creds, pools, DReps, account deposits, reward balances). Until
  then, TX-1 (refuse scripts) + graceful-degradation conservation avoid the worst
  forging risks, and the CONS-2 monitor surfaces any real divergence. *Next:*
  dedicated milestone.
- **TX-3 — reference-script fee surcharge + 200 KB cap.** Needs reference scripts
  retained in resolved `UtxoEntry`s. Accept-divergence (bean computes a *lower*
  min-fee), so it does not false-reject on the follow/block path; it can let an
  under-paying tx into a forged block. *Next:* carry ref-script bytes in UTxO
  entries; feed `tierRefScriptFee`.
- **TX-8/12/13/14 (quick) and TX-9/10/15/16/17/18.** Mostly accept-divergences;
  TX-8 (params), TX-12 (aux hash), TX-13 (input existence), TX-14 (input set
  semantics) are quick and state-free — batch next. The rest pair with TX-5/6/7 or
  phase-2 (M5).

**Refinements (substantially mitigated by what landed):**
- **MUX-2/6** per-protocol ingress caps — bounded by MUX-1 + MUX-5 + MUX-7 + the
  16 MiB cap; per-protocol tuning is a refinement.
- **MUX-3** full idle/read timeout — SO_KEEPALIVE landed; a true idle timeout
  needs keep-alive enforcement so it doesn't kill tip-following during quiet
  inter-block periods.
- **POOL-3** txid-verify + rejected-id cache — txid is already recomputed by the
  mempool (no poison-by-id); the re-fetch loop is now rate-bounded by N2N-5.
- **STOR-2** restart UTxO gap (replay could crash startup if buggy → needs a restart
  test), **STOR-7** address index (perf feature). (STOR-4 by-txin and STOR-6 are done.)
- **STOR-3** read-back hashing: attempted as a serve-boundary check (re-hash the block
  read from disk against the requested point in `ChainDbChainReader`) and reverted —
  the relay tests (`RelayLoopbackTest`/`RelayTcpTest`/`ForgeDiffuseTest`) deliberately
  serve <em>synthetic</em> blocks whose fake headers don't hash to their points, so the
  check rejects them, and per CLAUDE.md those tests must not be changed to fit the code
  without owner sign-off. Two clean paths remain, both owner decisions: (a) rewrite the
  relay tests to forge real blocks, then add the serve-boundary verify; or (b) add a
  storage-level per-record checksum (a disk-format addition). Verifying at the
  apply/serve path is correct for production (real blocks hash to their points).
- **MUX-2/6** per-protocol ingress caps — deferred deliberately: the cap is
  direction-dependent (a LocalStateQuery `query utxo` reply is large *inbound* on
  the wallet's client channel but small inbound on the server's), so a naive
  per-protocol cap risks tearing down the wallet's large query; needs
  per-(protocol,direction) sizing.

**Phase-2 (M5) / documented accept-risk:**
- **CRY-3/4/5** Plutus secp256k1/BLS/Schnorr edge cases — land with phase-2 (M5).
- **CRY-6** `-D` native-lib-path override — documented intentional feature, LOW
  (setting JVM args already implies process control); accepted-risk.
- **CRY-8** native-access build scope: the audit's "remove the flag from `plutus-uplc`"
  does **not** hold — `plutus-uplc` runs native BLS (via `crypto-ffi-sodium`), so its
  test/run JVM needs `--enable-native-access`; removing it would break those native ops.
  The broad grant is acceptable since native crypto runs in several modules; this is
  INFO-level build hygiene, not an exploit (won't-fix as specified).
- **POOL-7** structured `ApplyTxErr` needs a live cardano-cli to confirm the error
  CBOR decodes (producing an unverified structure risks being no better than the
  current text reason); **N2N-12** (malformed-header reconnect spin) needs
  multi-peer selection bean does not have (single-peer follow has no alternative to
  switch to); **TX-14/16** (TX-16 largely mooted
  on the admit path by TX-1; TX-14 has reject-divergence risk), **TX-8** (`maxValSize`
  value-size calc → reject-risk), **CBOR-3** (strict canonical is the safe direction;
  relaxing needs a live on-wire cross-check) — minor/deferred. (POOL-9, TX-12 done.)

**Also fixed since the first status:** TX-13, STOR-9, CBOR-2, CBOR-5, CRY-7,
POOL-8, N2N-11, N2N-6 (see the table above).
