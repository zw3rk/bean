---
type: Plan
title: "Conway → Dijkstra hard-fork readiness — implementation plan"
---

# Conway → Dijkstra hard-fork readiness — implementation plan

> **Purpose.** A step-by-step, reasoned plan to take cardano-bean from a
> **Conway-only** node to one that **traverses the Conway→Dijkstra hard fork** —
> first as a follower/relay/wallet-backend, then as a validating node, then
> (optionally) as a Dijkstra block producer. Captures the upstream-grounded spec
> basis, the exact integration points, a staged milestone breakdown (M7.0–M7.4),
> the cross-check strategy, and the in-flux risks.
>
> **Decision:** [ADR-0012](../decisions/0012-era-agnostic-architecture.md)
> (era-agnostic architecture). **Today's behaviour:** bean is wired to Conway and
> **fails loud** at a new era's blocks (it will *stall* at the boundary, not
> corrupt) — see §1.
>
> **Leios.** The Dijkstra era's headline throughput feature (CIP-0164, Linear Leios)
> is planned separately in [leios-implementation.md](leios-implementation.md)
> (the **M9** series, building on M7.1+ here) — digest
> [../research/leios/cip-0164.md](../research/leios/cip-0164.md). This plan covers the
> era *foundation* (header/body/tx codecs, follow, validate); Leios layers the EB
> pipeline, BLS voting, and certificates on top.
>
> **Status:** **M7.0 (era-agnostic foundation) — DONE** (commits 76d54f3 · b090d35 ·
> 953b903): the `Era` model + registry, block/header decode routed through it
> (Dijkstra now *recognised + named*), and every era constant derived from `Era`. The
> Dijkstra spec is **pre-freeze** (see §7), the mainnet fork unscheduled (~2027), so
> **M7.1+ (Dijkstra byte codecs) stay gated on the ledger CDDL freezing** — not started.

---

## 1. Why — what breaks today, and what doesn't

bean is statically Conway. Era identity is hard-coded in a handful of constants
(`BlockHeader.CONWAY_ERA=6`, `BlockView.CONWAY_BLOCK=7`, `GenTx.CONWAY_ERA_INDEX=6`,
`LocalStateQueryDispatcher.CONWAY_ERA_INDEX=6`, the `ForgeLoop` era wrappers) and
every CBOR codec is a static method on a `Conway*`-named class. There is **no era
abstraction**.

What happens at the fork, today:

- **It stays connected.** The N2N handshake is not the wall — on master,
  `CardanoNodeToNodeVersion2` maps *all* eras (Byron…Dijkstra) to the same wire
  version, so a peer negotiating N2N v14/15/16 still ships era-8 blocks. bean
  doesn't need a new handshake version just to *receive* Dijkstra blocks.
- **It then stalls.** `BlockHeader.decode`/`BlockView.decode` recognise only era
  index 6 / block arm 7; everything else returns a sentinel view, and
  `NodeFollower` skips/▸throws on a non-Conway header. So bean follows up to the
  boundary and then stops advancing. This is **fail-loud, not silent corruption**
  (a deliberate property — `requireConway()` asserts).
- **Re-bootstrap won't rescue it** either: `SnapshotLoader.walkToNewEpochState`
  walks the HFC telescope to its last arm generically but then decodes that arm
  with Conway's positional layout, so a Dijkstra snapshot mis-aligns.

Crucially, **bean is *downstream* of hard-fork enactment.** The HardForkInitiation
governance action, the threshold voting, and the epoch-boundary protocol-version
bump are performed by the *network*. bean only has to **recognise the era it sees
on the wire** and translate its own (UTxO-centric) state across the boundary. It
does **not** need to implement governance enactment to traverse the fork as a
follower. (It would, to be a standalone authority — out of scope.)

## 2. Spec basis (upstream-grounded)

All facts below are confirmed against **upstream GitHub master/HEAD** (never the
local checkouts — local `cardano-ledger` is from 2023 and has no Dijkstra; see
[[ground-in-upstream-github]]), pinned at:

- `IntersectMBO/cardano-ledger` @ `cd8b7fab8365…` (2026-06-03) — `eras/dijkstra/impl/cddl/data/dijkstra.cddl`, `libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs`.
- `IntersectMBO/ouroboros-consensus` @ `04a5353c8d9f…` (2026-06-10, branch **`main`**) — `…/Cardano/Block.hs`, `…/Cardano/Node.hs`, `cddl/node-to-node/*`.

**Era identity.** Dijkstra is `CardanoEras` 0-based index **7** (Byron=0 … Conway=6,
Dijkstra=7). Wire arms: blockfetch **`[8, dijkstra.block]`** (Byron is arm 0 with
no arm 1, so the block-envelope tag is 8 while the `ns8` telescope index is 7);
chainsync header and txsubmission2 tx are the **8th `ns8` element = 0-based index 7**.
Protocol **major version 12** (`ProtVerLow=ProtVerHigh=12`; Conway is 9–11).
Triggered by a Conway `HardForkInitiationAction` proposing `(12, 0)`.

**Versions.** N2N supported up to **V_16** (released V_15); N2C up to **V_23**.
All these versions enable every era including Dijkstra, so the version gates
*which queries cardano-cli can ask*, not *whether Dijkstra blocks arrive*.

**What changes Conway→Dijkstra (the real deltas — this is NOT "byte-identical"):**

| Area | Conway | Dijkstra | Source |
|---|---|---|---|
| **Header body** | 10-field array, `major_protocol_version 0..12` | **same 10-field shape**, bound `0..13` | dijkstra.cddl |
| **Block body** | segregated `[bodies, wits, aux, invalid]` (4 parallel arrays) | **CIP-176 non-segregated**: `block=[header, block_body]`, `block_body=[invalid_transactions, [* transaction], peras_certificate]`, each block-internal `transaction=[body,wits,aux]` (no is_valid) | dijkstra.cddl |
| **Tx body** | key 14 `required_signers` | key **14 `guards`**; **new** 23 `sub_transactions`, 25 `direct_deposits`, 26 `account_balance_intervals` (no key 24); keys 0–22 else unchanged | dijkstra.cddl |
| **Redeemers** | flat array **or** map | **map-only**; new tag **6 = guarding** | dijkstra.cddl |
| **`is_valid`** | per-tx flag present in all forms | **two forms** (CIP-167): the **block-internal** tx drops it (`[body,wits,aux]`); the **transmission/mempool** tx keeps it — `transaction_mempool = transaction / [body, wits, true, aux]`, where is_valid is **optional (`OmitC`, default true) and `false` is rejected**. bean's N2N TxSubmission2 + N2C GenTx/LocalTxSubmission ride the 4-element transmission form. | dijkstra.cddl, `Dijkstra/Tx.hs` |
| **TxOut** | alonzo/babbage output | **unchanged** (translation = `upgradeTxOut`, ≈ identity) | dijkstra.cddl + CanHardFork.hs |
| **PParams** | keys …33 (`minfee refScriptCoinsPerByte`) | **+ keys 34–37** (refScript repricing) | dijkstra.cddl |
| **Plutus** | V1/V2/V3 | **+ V4** (`language=3`, script-hash tag `\x04`, aux-data slot 5) **but no `plutus_v4_script` witness-set key yet (still ends at key 7)** — in flux | dijkstra.cddl |
| **Sub-tx rules** | — | new `SUB*` STS family (SUBUTXO/SUBUTXOW/SUBCERT/…); new predicate failures | CHANGELOG |
| **State translation** | — | LedgerState `translateEra'` with `noNewTickingDiffs`; TxIn `coerce`, TxOut `upgradeTxOut`; ChainDepState `translateChainDepStateAcrossShelley` (Praos, identity) — **no UTxO restructuring** (`utxoTablesAreEmpty`) | CanHardFork.hs, Translation.hs |

**Net read:** the *consensus* layer (header, Praos, nonces, KES/VRF, the
state-carry-over) is a **soft** transition — nearly identical to Conway. The
*ledger* layer is where the work is: a new **block-body layout** (CIP-176), a new
**block-body hash** preimage, a changed **tx body**, **map-only redeemers**, and
the **sub-transaction** machinery (CIP-118 — the headline feature).

> **Deployed transmission form on magic-164 (bean-index #120).** The `is_valid`
> row above reads the *CDDL* as `transaction_mempool = transaction / [body, wits,
> true, aux]` — i.e. a 4-element transmission form with an optional `is_valid`.
> The **deployed leios-prototype** (magic-164), however, only lands the **native
> 3-element `transaction`** (`[body, wits, aux]`); bean's own
> `DijkstraTx.decodeTransaction` matches that reality — it **requires exactly 3
> elements and rejects the 4-element array**. A Conway `cardano-cli build-raw`
> still emits the 4-element `[body, wits, is_valid, aux]` envelope, so a tx
> submitted over N2C on a Dijkstra chain must be **re-wrapped to the 3-element
> shape** before it is diffused/forged. bean does this at the **single mempool
> admission point** (`Mempool.admit` consults a live-tip-is-Dijkstra predicate →
> `Tx.asDijkstraShape` / `standaloneCborDijkstra`): the body is untouched, so the
> txid and every witness stay valid; only the envelope arity changes. Storing the
> native shape makes N2N diffusion (`[7, #6.24(3-element)]`), the N2C tx-monitor
> and the forge all consistent. This **supersedes the reverted #121**, which
> re-tagged the era arm 6→7 *without* stripping `is_valid` and so diffused an
> era-malformed `[7, 4-element]` (regressing value txs). Value transfers had
> slipped through only because bean previously tagged them Conway era-6 and the
> upstream forward-translated them; cert / pool-registration txs do not survive
> that translation, so they needed the native era-7 3-element form to land.

## 3. Design decision — era as an explicit dimension

(Full rationale: [ADR-0012](../decisions/0012-era-agnostic-architecture.md).)

Introduce an `Era` enum (`CONWAY`, `DIJKSTRA`, …) plus a small **era registry**
that maps an era to its wire identity and its codecs:

- `Era.blockArm()` (7/8), `Era.nsIndex()` (6/7), `Era.protocolMajor()` window.
- An `EraCodec` facade resolving the era-varying pieces: header decode/verify,
  block-body decode + **body-hash**, tx-body/witness decode, TxOut encode, pparams
  decode. Conway is one implementation; Dijkstra a second.

The registry is the single place that knows "which eras exist." Decode entry
points take the decoded era tag and dispatch; they no longer `requireConway()`.
This is a **behaviour-preserving refactor** when only Conway is registered (M7.0),
then purely additive when Dijkstra is registered (M7.1+). It mirrors how
ouroboros-consensus models the Cardano HFC as a telescope of per-era blocks, and
honours ADR-0004's "adding an era is a new union arm, not a rewrite."

### M-06/M-07 release gate

The adversarial review found that normal-path admission and non-segregated block
projection remain Conway-shaped, while the staged Dijkstra original-body and
credential parsers do not yet provide the duplicate, arity, discriminant,
uniqueness, and full-consumption checks required of a production codec. These are
deliberately deferred capability gaps while the Musashi prototype and ledger CDDL
remain moving targets; implementing a speculative native codec here would create
more consensus risk than it removes.

`Regression_adversarial_m06_m07_dijkstra_codec_gate` therefore blocks promotion
of `Era.DIJKSTRA.codecsImplemented` while either condition remains. Do not flip
that capability as part of ordinary Leios or forging work. Promotion requires a
source-reviewed native admission/block dispatch, the strict original-body parser,
and their upstream differential vectors; update the guard only in the same change
that supplies and verifies those prerequisites.

Likely home: a thin `ledger-api`/era-abstraction surface (interfaces + the `Era`
enum + registry) that `network-protocols`, `ledger-conway`, the new
`ledger-dijkstra`, `consensus`, and `node-app` all depend on. Keep `ledger-conway`
and `ledger-dijkstra` as sibling era modules implementing the same interfaces.

## 4. Integration map — where era-branching goes

From the code survey (file → method → current shape → branch point):

| Path | Class · method | Today | Change |
|---|---|---|---|
| **decode (header)** | `network-protocols` `BlockHeader.decode` | era≠6 → sentinel | dispatch era→header decoder; Dijkstra header is Conway-shaped (accept pv≤13) |
| **decode (block)** | `network-protocols` `BlockView.decode` | era≠7 → sentinel | dispatch era→block-body layout (Conway 4-segment **vs** Dijkstra CIP-176) |
| **follow** | `node-app` `NodeFollower.persistRolledForwardBlock` / `fetchValidatedBlock` | `if(!isConway) skip/throw` | accept registered eras; thread era to body decode + validator + body-hash check |
| **block body** | `ledger-conway` `ConwayBlockBody.decode` | 4 parallel segments | add `DijkstraBlockBody.decode` for `[invalid_transactions, [*tx], peras_cert]` |
| **tx body** | `ledger-conway` `ConwayTx.decodeBody` | key switch 0–22 | `DijkstraTx.decodeBody`: keys 14=guards, 23/25/26 new; reuse 0–22 |
| **validate** | `ledger-conway` `LedgerValidator.applyBlockTransaction` | Conway phase-1 | era-parameterised rule set; Dijkstra adds SUB*/guards/direct-deposits/account-balance |
| **snapshot** | `ledger-conway` `SnapshotLoader.walkToNewEpochState` / `loadProtocolParams`; `MemPackTxOut` | last-arm-is-Conway; positional pparams | era-detect the telescope's current arm; Dijkstra NewEpochState + pparams (34–37) layout; MemPack TxOut likely unchanged (verify) |
| **N2C query** | `node-app` `LocalStateQueryDispatcher` (`GetCurrentEra`, `QueryIfCurrent`, `GetInterpreter`, pparams); `GenTx` | hard-coded era 6, single unbounded era | dynamic current era; dispatch QueryIfCurrent by era; real era-history; GenTx era 7 unwrap |
| **tx submit/diffuse** | N2N `TxSubmission2` (`CONWAY_ERA=6`, encodes/throws on tx era arm); N2C `LocalTxSubmission`; `MempoolTxMonitor`/LocalTxMonitor (`CONWAY_ERA_INDEX=6`); `Mempool` | hard era 6, **rejects** non-Conway tx arm | accept era-7 tx arm; decode the **transmission form** `[body,wits,is_valid?,aux]` (is_valid optional/true, reject false); preserve original body bytes for txid/script_data_hash |
| **forge** | `consensus` `ForgeLoop` / `BlockForge` / `HeaderValidator` | era 6/7 wrappers; 10-field header; 4-segment body | era-parameterise wrappers + body assembly (CIP-176) + body-hash; header stays 10-field; thread enacted pvMajor (12) into KES preimage |

## 5. Staged plan (M7.0 – M7.4)

### M7.0 — Era-agnostic foundation — ✅ DONE *(behaviour-preserving; 76d54f3 · b090d35 · 953b903)*
- Add `Era` enum + registry + `EraCodec` interfaces (§3). Replace the hard-coded
  era constants with registry lookups. Thread an `Era`/codec parameter through the
  decode→follow→serve→forge seams. **Only Conway registered.**
- **Tests:** all existing unit/property/integration tests pass unchanged; the live
  soak stays zero-divergence vs the stock-node oracle. `verify-rules` green.
- **DoD:** identical wire/behaviour to today, but the seams exist. Zero spec risk
  (independent of the Dijkstra spec freezing).

### M7.1 — Dijkstra wire recognition + passive follow
- Register Dijkstra (arm 8 / ns index 7 / pv 12). Implement:
  - **Dijkstra header** decode + KES/VRF/leadership verify (Praos — reuse Conway
    `HeaderValidator`; accept era index 7 and pv≤13). **Thread the enacted protocol
    major (12) into the KES preimage** `serialize'(pvMajor, header_body)` — do not
    pin a Conway constant; verify against a golden Dijkstra header.
  - **CIP-176 block-body** decode (`[invalid_transactions, [*tx], peras_cert]`) **and
    the Dijkstra block-body hash** — note this changed in *kind* (§6), not just
    preimage; pin a golden vector.
  - **Dijkstra tx-body** decode sufficient to update the UTxO (inputs/outputs/mint/
    fee + recognise guards/sub_transactions/direct_deposits/account_balance).
    **Preserve the original body bytes** — txid and script_data_hash hash the
    original bytes, never a re-encode (the CBOR-in-CBOR discipline extends here).
  - **Tx submit/diffuse** (preserve the M4.x role across the fork): accept the
    era-7 tx arm in N2N `TxSubmission2`, N2C `GenTx`/`LocalTxSubmission`, and
    `LocalTxMonitor`; decode the **transmission form** `[body,wits,is_valid?,aux]`
    (is_valid optional/true, reject false).
  - **Snapshot**: load a Dijkstra-era snapshot (NewEpochState + pparams 34–37).
    The cross-boundary state-carry is *expected* ≈ identity (`upgradeTxOut`/`coerce`,
    `utxoTablesAreEmpty`) and MemPack TxOut *expected* unchanged — **verify both with
    golden vectors, do not assume.**
  - **N2C**: dynamic `GetCurrentEra`, `QueryIfCurrent` era-7 dispatch, `GenTx` era-7
    unwrap (pparams already served byte-exact).
- **DoD:** on a devnet that hard-forks Conway→Dijkstra (§8), bean follows across the
  boundary, persists blocks, verifies headers, and serves `query utxo`/`tip`/
  `protocol-parameters` matching a stock-node oracle for ≥1 epoch past the fork.

### M7.2 — Dijkstra phase-1 validation
- Era-parameterise `LedgerValidator`; implement Dijkstra UTXO/UTXOW deltas: `guards`
  (replaces the required-signers witness check), `direct_deposits` &
  `account_balance_intervals` in value conservation, **map-only redeemers**, and the
  **sub-transaction** validation (the `SUB*` rule family — the largest piece).
  Reject pre-V4 scripts that touch Dijkstra-only features (per the new ledger
  errors). Plutus phase-2 stays deferred (M5); V4 treated as deferred-authorized.
- **DoD:** zero phase-1 divergence vs the oracle across the fork for ≥1 epoch on the
  devnet (the soak harness, extended to span a fork).

### M7.3 — Forge Dijkstra blocks *(SPO; optional / owner-gated)*
- Era-parameterise `ForgeLoop`/`BlockForge`: pv 12 header (10-field) + CIP-176
  non-segregated body + the new body-hash.
- **DoD:** a stock node adopts bean's forged **Dijkstra** block byte-for-byte on a
  Dijkstra devnet (the M3.5-style inverse cross-check).

### M7.4 — Era history + enactment awareness
- Serve a **real multi-era era-history/interpreter** (Conway→Dijkstra boundary) so
  cardano-cli slot↔time conversions are correct across the fork. (Bean's current
  single-unbounded-era summary is already wrong pre-fork; this fixes both.)
- **Track the current era / enacted protocol version.** Note the asymmetry:
  following *blocks/txs* needs no era tracking (the wire era-tag is self-describing,
  so codec dispatch is tag-driven — this is what §1's "downstream of enactment"
  means). But the **snapshot-bootstrap** path (which arm of the telescope is
  current?) and **N2C era replies** (`GetCurrentEra`, era-history) have no wire tag
  to lean on — they require the node to actually know the current era. Source it
  from the followed chain's enacted protocol version / the snapshot's telescope
  depth. This is required for correct bootstrap + N2C, not for block-follow.

## 6. Cross-cutting

- **Handshake versions.** Not a blocker to *follow* (all eras share the N2N version),
  but keep current: confirm/raise bean's N2N support toward V16 and N2C toward V23
  so a post-fork `cardano-cli` negotiates and can ask Dijkstra-era queries. Keep it
  **dynamic** — negotiate, don't hard-code a Dijkstra version (it is not published).
- **Snapshot/bootstrap.** Two paths must work: (a) bootstrap from a Conway snapshot
  and follow *across* the boundary (state-carry is ≈ identity for UTxO/nonces); (b)
  bootstrap from a post-fork Dijkstra Mithril snapshot (needs the Dijkstra
  NewEpochState/pparams navigation). MemPack TxOut is expected unchanged — verify.
- **Block-body hash.** The single highest-risk consensus detail. CIP-176 changes the
  body hash in *kind*, not just its preimage: Conway's `block_body_hash` is a
  merkle/segment-hash composition over the four segregated segments; Dijkstra's
  (`Dijkstra/BlockBody/Internal.hs`, `hashBlockBody = blake2b` over the **serialized
  `[invalid_transactions, txs, peras_cert]` bytes**) is a flat hash of the
  non-segregated body. **The Dijkstra CDDL still carries a stale inline comment
  `block_body_hash : hash32 ; merkle triple root` — do NOT follow it.** Header
  verification *and* forging depend on this; implement it as its own task with a
  pinned golden vector.

## 7. Risks & the in-flux discipline

The Dijkstra spec is **pre-freeze**. Confirmed-unstable as of 2026-06:
- **No `plutus_v4_script` witness-set key** yet (witness set still ends at key 7),
  although V4 exists as a script alt-arm and aux-data slot — an inconsistency.
- **`peras_certificate = bytes/ nil`** is a placeholder; Peras (CIP-140) header/cert
  machinery (`DijkstraEraBlockHeader`, `PerasKey/PerasCert`) is landing and may
  change the header.
- **Plutus V4 cost-model** arity is `TBD`.
- **`is_valid`** is mid-deprecation.
- The non-CIP-118 feature slate (CIP-23/50/112/156/159/160/163/164/167/176/181) is a
  *prioritisation shortlist*, not locked contents.

**Discipline:** (1) build M7.0 now — it has no spec dependency. (2) Do **not** commit
Dijkstra byte-format codecs against a moving target; gate M7.1+ on the ledger CDDL
freezing, and **re-pull `eras/dijkstra/impl/cddl/data/dijkstra.cddl` + the CHANGELOG
from upstream master immediately before** implementing each codec, pinning the
commit in the test vectors. (3) Treat every Dijkstra codec as carrying both positive
and negative golden tests ported from upstream (rules 4/8).

## 8. Testing & cross-check strategy

- **Golden vectors from upstream.** ouroboros-consensus carries Cardano golden/
  roundtrip vectors (`…/Test/Consensus/Cardano/Examples.hs`, `…/Translation.hs`,
  `GenCDDLs.hs`) and cardano-ledger ships Dijkstra CDDL + conformance fixtures —
  port these for header/block/tx/translation (rule 3: study, don't transliterate;
  rule 4/8: positive + negative).
- **Fork devnet.** Extend the existing `create-testnet-data` devnet recipe to a
  Conway devnet configured to hard-fork to Dijkstra at a chosen epoch (once a
  cardano-node build supports Dijkstra). Run bean as a follower across the boundary.
- **Oracle cross-check, across a fork.** Reuse the soak harness
  ([m6-soak-crosscheck](../runbooks/m6-soak-crosscheck.md)): bean vs a stock node on
  the fork devnet, gating on ≥1 epoch of zero divergence **after** the boundary
  (tip/pparams/utxo). The harness's epoch-boundary path already exercises a
  rollover; here the rollover *also* changes era.
- **Forge interop (M7.3).** The M3.5 inverse: a stock node adopts bean's Dijkstra
  block.

## 9. Sequencing & timing recommendation

1. **Now:** M7.0 (era-agnostic refactor). High value, zero spec risk, unblocks
   everything, and improves today's code (kills the scattered Conway constants).
2. **Near ledger freeze:** M7.1 (follow) → M7.2 (validate). These are the
   fork-survival core; do them against a pinned, frozen CDDL.
3. **As needed:** M7.3 (forge, only if bean operates as an SPO across the fork) and
   M7.4 (era history — pull earlier if cardano-cli time-conversion correctness is
   wanted before the fork, since it's already broken).

The mainnet fork is unscheduled (≈2027 community estimate), so there is runway —
spend it on M7.0 and on tracking the spec to freeze, not on chasing a moving CDDL.

## 10. Open questions / decisions to make

- **Module shape:** a new `ledger-api` abstraction module + sibling
  `ledger-dijkstra`, vs growing `ledger-conway` into a multi-era module? (Plan
  assumes the former; confirm in ADR-0012.)
- **Validation depth at the fork:** is M7.1 (follow + serve, no Dijkstra phase-1)
  an acceptable "survive the fork" milestone for bean's role (relay/wallet-backend),
  deferring M7.2? (UTxO-correctness over N2C only needs M7.1.)
- **Sub-transactions (CIP-118)** are a substantial validation feature — scope M7.2
  to "decode + structurally validate" first, full SUB* rules second?
- **Peras (CIP-140):** if Peras ships *with* Dijkstra, the header/cert work expands
  M7.1/M7.3 materially — track whether Peras is in-fork or later.
