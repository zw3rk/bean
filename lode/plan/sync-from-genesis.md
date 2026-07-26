---
type: Plan
title: "Sync from genesis — full historical validation (M8)"
---

# Sync from genesis — full historical validation (M8)

> **Current module note (2026-07-26).** ADR-0041/LEAN-07 retired the unused one-enum
> `ledger-api` placeholder. The module diagrams and M8.0b progress entry below are preserved as
> historical implementation evidence, not as a current project or permission to recreate a generic
> ledger facade. A future seam requires real consumers and a bounded capability-specific contract.

> **Purpose.** A step-by-step, gated plan to take cardano-bean from a
> **Conway-snapshot-bootstrapped** node to one that can **replay and validate the
> chain from genesis** (Byron → Shelley → Allegra → Mary → Alonzo → Babbage →
> Conway), re-deriving the entire ledger state itself and trusting nothing but the
> genesis configuration — **while keeping the Mithril snapshot fast-sync
> ("turbodaedalus") as a first-class path**.
>
> **Scope decision (owner, 2026-06-17): _Full ledger replay_.** Not header
> provenance only, not all-era decode only — bean computes the UTxO/ledger state
> from slot 0 by applying every block under each era's real ledger rules. This is
> the **maximally-trustless reference-verifier** posture.
>
> **This reverses a standing decision.** [ADR-0013](../decisions/0013-genesis-sync-and-bootstrap-trust.md)
> (four-pass researched, 2026-06-15) *reaffirmed* [ADR-0004](../decisions/0004-conway-snapshot-bootstrap.md)
> and **deferred** genesis sync — but named the exact trigger to reconsider:
> *"if bean's mission changes to being a maximally-trustless reference verifier
> (trusting nothing but the genesis files)."* The owner has pulled that trigger.
> **A new [ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)
> supersedes both ADR-0004 and ADR-0013.** This plan executes what ADR-0013 scoped
> as deferred: *"two milestones — M(Byron) + M(intermediate-eras)."*
>
> **Grounded in:** the [genesis-sync research digest](../research/genesis-sync/README.md)
> (four passes, upstream-pinned `cardano-ledger@cd8b7fab` / `ouroboros-consensus@main`,
> 2026-06-15). Facts and `file:line` citations below are from that digest unless
> noted; re-confirm against upstream master at implementation time (local checkouts
> are 2023-stale).
>
> **Status:** IN PROGRESS — the M8.0 foundation has begun (see §10 Progress log). A
> standalone-node-scale effort (Byron alone ≈ 20–22k LOC upstream; "comparable to a
> large fraction of the original M1–M6"). Sequenced to de-risk: testnets before
> mainnet, per-era-boundary snapshot brackets before contiguous replay, phase-1
> before phase-2-exact, and **the snapshot reused as the replay oracle** at every step.
>
> **Relation to the other era plan.** [M7 / ADR-0012](dijkstra-hardfork.md) extends
> the chain *forward* (Conway→Dijkstra). M8 extends it *backward* (Byron…Babbage).
> Both ride the same seam — the `Era` registry built in **M7.0**. But note ADR-0013's
> caveat: **arm-registration alone does not cover consensus** — Byron PBFT and TPraos
> are *new consensus protocols*, not just new codec arms.

---

## 1. What "from genesis" means here — and the turbodaedalus constraint

bean today (the "Amaru row" of [comparison.md](../research/reference-nodes/comparison.md)):
bootstrap from a **Conway `NewEpochState` snapshot**, then follow the tip. Byron and
every intermediate era are **skipped** (`FullNodeMain.java` Conway-snapshot-only
boot; `SnapshotLoader` walks the HFC telescope straight to the Conway arm). The
"turbodaedalus" fast-sync *is* this snapshot path. Since ADR-0013/0014 it is no
longer blindly trusted: bean now **verifies the Mithril certificate in-node**
(`node-app/.../mithril/` + `MithrilSnapshotVerification`: STM aggregate-BLS chain to
the pinned genesis vkey, AVK Merkle tree, ancillary Ed25519, cardano-database
Merkle-root content binding). So today's trust posture is *"honest-stake-majority +
pinned genesis vkey,"* not *"whoever served the bytes."*

**M8 adds a second bootstrap mode and keeps the first.** Three boot strategies
behind one `Bootstrap` seam:

| Mode | What it does | Trust root | When |
|---|---|---|---|
| **`snapshot` (turbodaedalus)** | Verify the Mithril cert (already shipped), load the snapshot, follow forward. *Unchanged, stays default.* | Honest-stake-majority + pinned Mithril genesis vkey | Fast operational boot (<30 min mainnet) |
| **`genesis`** | Apply every block from slot 0 under each era's rules; re-derive state. | **Genesis files + their pinned hashes only** | Trustless / archival boot (>24h mainnet) |
| **`verify`** | Replay from genesis **and** load a snapshot; assert the replayed state equals the snapshot at its point before trusting it. | Genesis **and** Mithril, cross-checked | Audit a snapshot; defeats the long-range attack |

**Why this matters (the motivation, per the digest §4).** A snapshot-bootstrapped
PoS node cannot, by itself, distinguish the real history from a plausible
adversarial one — the **long-range / weak-subjectivity** attack. IOG's own Mithril
advisory warns a tampered snapshot could enable *"long-range attacks … even if
[nodes] sync from genesis"* — and the ledger-state ("ancillary") files are covered
only by a *single IOG Ed25519 key*, with today a *single aggregator*. Genesis sync
trusts **only the genesis files**; everything after is self-derived. (Ouroboros
Genesis / GDD makes from-genesis trustless against untrusted peers too, but is
*being rolled out, not yet universal* — today's sync still relies on trusted
bootstrap peers; that frontier is out of scope here.)

The keystone that makes this plan **gateable**: bean already decodes the Mithril
snapshot (`SnapshotLoader` → Conway `NewEpochState`; `tables` → MemPack UTxO). **A
genesis replay that reaches the snapshot's point must reproduce the snapshot,
field-for-field.** So the snapshot is the **oracle** for every replay stage, and the
`verify` mode is that gate promoted to a runtime feature.

**Non-negotiable design constraints:**

1. **turbodaedalus is preserved and never regressed** (gate **G-TURBO**). M8 adds,
   never removes. The shipped in-node Mithril verification stays green throughout.
2. **No new *native/FFM* crypto primitive** (rule 10). Every era's consensus and
   witnessing reuses primitives bean already binds (Ed25519, Blake2b-256/224, VRF
   draft-03, KES `Sum6KES`, secp256k1, BLS). **Byron does add SHA3-256, canonical-
   JSON (Galois variant), and Base58** — but SHA3 comes from BouncyCastle and the
   others are pure-Java encodings, so **no new native dependency** (§3).
3. **Era dispatch goes through the `Era` registry** (M7.0), never new scattered
   constants. `native-access-check` + `dependency-direction-check` (in
   `verify-rules`) keep the new modules honest.

---

## 2. The surface — era matrix (what is new vs. what is reuse)

Cardano spans **three consensus protocols** and **seven ledger eras** before
Conway. Framing for effort (digest §2–3): **Conway is the hardest ledger era and it
is done** (upstream Conway *is* "Babbage + governance"), so a Conway-complete node
already implements the deterministic phase-1 superset. The genuinely *new* surface
is concentrated in: **Byron (a separate node), TPraos (the consensus discontinuity),
the overlay/`d` leader-election, Plutus V1/V2, and a handful of backward ledger
deltas + boundary translations.**

> ⚠️ **Grounding discipline.** Local `cardano-ledger`/`ouroboros-consensus` are
> 2023-stale. Re-pull each era's CDDL + rules from **upstream master** before its
> codec, pin the commit in the vectors. This table is a map, not a spec.

| Era | Consensus | Telescope / block arm | Proto major* | Codec sizing (digest §3) | Plutus | Genuinely new for bean |
|---|---|---|---|---|---|---|
| **Byron** | **Permissive BFT (OBFT)** | 0 / 0 | 0–1 | **Wholly different**: MainBlock + EBB; `TxOut=(Address,Word64)`; addresses `[#6.24(bstr .cbor [root,attrs,type]), crc32]`; own update system | — | **A second node** (~20k LOC): OBFT round-robin over ~7 genesis keys (`slot mod numCoreNodes`) + Ed25519 sig + issuer-is-current-delegate + signing-quota; **DELEG state machine** (heavy certs activate `2k` slots later); **double-hash `Blake2b224(SHA3-256)`**, CRC32, Base58, canonical-JSON; **EBB tag-prefix hashing** (`\130\NUL` EBB / `\130\SOH` main); genesis UTxO (AVVM + bootstrap); Byron→Shelley translation |
| **Shelley** | **TPraos** | 1 / 2 | 2 | Structural variant: TPraos header + smaller block envelope + array-only TxOut + coin-only value + 3-key witness set + `ttl` | — | **TPraos header (11 fields, TWO VRF certs)**; **overlay/`d` leader election** (genesis-delegate slots while `d>0`); the staking/rewards/epoch-boundary base; **MIR + genesis-delegation certs (tags 5/6) + genesis-quorum witness rule** (the net-new backward chunk) |
| **Allegra** | TPraos | 2 / 3 | 3 | Shelley + timelocks, validity intervals; no tokens | — | Timelock native scripts (bean has the Conway form); validity interval. **Shelley→Allegra AVVM cleanup** (`returnRedeemAddrsToReserves` — partitions the *whole* UTxO; the one expensive translation) |
| **Mary** | TPraos | 3 / 4 | 4 | + multi-asset `Value=(coin,multiasset)`, mint | — | Mary multi-asset value/mint (back-port the Conway form) |
| **Alonzo** | TPraos | 4 / 5 | 5–6 | "**Conway tx + TPraos header**": is_valid/redeemers/plutus_v1/collateral/value/optional-datum TxOut all work; Alonzo genesis (cost models/prices/exunits); `coinsPerUTxOWord`; collateral ada-only/no-return | **V1** | Plutus **V1** (TxInfo V1 + V1 builtins/cost model); two-phase validation **under TPraos** |
| **Babbage** | **Praos** *(TPraos→Praos at Vasil)* | 5 / 6 | 7–8 | **≈ free off Conway** (decode-leniency: accept tx-body key 6 `update`, cert tags 5/6, no set-258 wrapper); `coinsPerUTxOByte`=Conway | **V2** | Plutus **V2** (TxInfo V2 + V2 builtins/costs); **header is Praos — reuse bean's** |
| **Conway** | Praos | 6 / 7 | 9–11 | **DONE** (the template) | V3 | — |
| _Dijkstra_ | _Praos_ | _7 / 8_ | _12_ | _(M7, forward)_ | _V4_ | _(separate plan)_ |

\* Confirm intra-era bumps (Alonzo 5→6, Babbage 7→8, Conway high) against upstream `Era.hs`.

**The two consensus jumps bean must add (digest §2–3):**

- **Byron OBFT (Permissive BFT)** — round-robin over the ~7 federated genesis keys
  (`slot mod numCoreNodes`); a block is signed by an Ed25519 **delegate** of the
  current genesis key; validation = sig + slot monotonicity + issuer-is-current-
  delegate (a delegate→genesis bimap) + a bounded per-key signing quota over a
  sliding `k`-window. **No VRF/KES/ocert.** Plus the **DELEG** machine. Entirely
  separate from bean's `consensus` (a Byron header has no ocert → instant fail
  today, `PeerHeaderValidator.java:177-180`).
- **TPraos** (Shelley–Alonzo) — Praos's ancestor and the **single largest,
  highest-risk line item** (a new protocol, not a delta):
  - **Header structurally differs** — TPraos `BHBody` is **11 fields with TWO VRF
    certs** (`bheaderEta` nonce idx 5, `bheaderL` leader idx 6); Praos is **10
    fields with ONE** `hbVrfRes`. A Praos decoder mis-aligns every field from idx 6
    on.
  - **VRF computed differently** — Praos: one `mkInputVRF`, then leader/nonce by
    hashing the single output with `"L"`/`"N"` (bean's Conway code). TPraos: **two**
    VRF evals against two domain-separated seeds (`seedEta=0`, `seedL=1` via
    `mkSeed`). bean's `"L"/"N"` path **cannot** be reused. *Same* libsodium VRF
    (draft-03, 80B) + KES — **no new crypto.**
  - **Overlay / `d` / OBFT slots** — while `d>0`, a `d`-fraction of slots are
    reserved for genesis delegates (identity check, not the stake lottery); `d=0` ⇒
    pure stake election but still the 2-VRF-cert header. Mainnet: overlay non-empty
    epochs 208–256, `d→0` epoch 257, **TPraos→Praos at Vasil (Alonzo→Babbage) epoch
    365**.

Babbage and Conway are **Praos** — bean's `HeaderValidator`/`LeaderElection`/
`PraosNonces` apply directly.

**Boundary translations (digest §3):** five HFC hard forks, almost all cheap
injective embeddings, **except**:
- **Byron→Shelley** — translate every Byron `TxOut` into a Shelley **bootstrap
  address** (byte-for-byte rewrap); seed the initial Shelley nonce **η₀ =
  `Blake2b256(raw shelley-genesis.json bytes)`** (⚠️ **not** the last Byron header —
  a corrected misconception, digest *Corrections*); slot length 20s→1s; EBBs stop.
- **Shelley→Allegra** — the AVVM cleanup above (whole-UTxO partition).

---

## 3. What bean already has (the accelerators) — and what's new

**Reuse (why this is two milestones, not a decade):**

- **CBOR codec** — general, tag-24/indefinite/canonical. ✓
- **Crypto — no new *native* primitive:** Ed25519 + Blake2b-256/224 + CRC32 (Byron
  blocks/addresses/witnessing + all eras), VRF draft-03 (TPraos *and* Praos — *same*
  primitive, TPraos just evaluates it twice), KES `Sum6KES` (TPraos + Praos
  opcerts), secp256k1 (Plutus V1/V2), BLS (V3 + Mithril). **Byron-only additions:**
  SHA3-256 (BouncyCastle has it), canonical-JSON (Galois variant), Base58 — pure-
  Java/library, **no new native dep**. Extended-Ed25519 (Byron `XPub`/`XSignature`)
  verify = plain Ed25519 over the first 32B.
- **Praos consensus** (`consensus/`): `HeaderValidator`, `LeaderElection`
  (`taylorExpCmp`), `PraosNonces`, `FixedPoint`/`NonIntegral`. → Babbage/Conway
  directly; the threshold math reuses for TPraos (the *header + 2-VRF + overlay* is
  the new part).
- **Conway ledger** (`ledger-conway/`): `LedgerValidator` (UTXO/UTXOW, native
  scripts, value conservation, min-fee, min-UTxO, validity interval),
  `Certificates`, `MultiAsset`/`MaryCompactValue`, `Rewards*`/`Pots`,
  `PoolDistribution`/`StakeSnapshot`, `ProtocolParams`, `MemPackTxOut`, `Addresses`,
  `NativeScript`. → the **template**; earlier eras are mostly feature-subsets
  (min-output-value has 4 formula bodies; ref-script fee tier is Conway-only;
  collateral/`is_valid` are Alonzo+).
- **Plutus** (`plutus-uplc/`): UPLC/CEK + builtins + cost models + `Data`-CBOR,
  targeting **V3** (M5). CEK core is shared; V1/V2 are different builtin sets + cost
  models + ScriptContext layouts, not a new machine.
- **Snapshot loader** + **MemPack** decode → **the replay oracle**.
- **Storage** (`storage/`): `ImmutableDb`/`ChainDb`/`VolatileDb`. → extend to
  genesis scale (~13.5M mainnet blocks, ~215 GB).
- **In-node Mithril** (ADR-0014, `SnapshotDownloader` + native BLS STM): downloads +
  **verifies** snapshots in-process. Mithril also serves the **immutable blocks**
  incrementally (by immutable-file range) — a download path for the replay input.
- **Already era-agnostic / pre-wired (digest §1 audit):** the **mini-protocols**
  stream opaque era-tagged bytes (no change needed); `EpochSchedule.java` already
  encodes the **Byron-epoch / Shelley-first-slot split** per network
  (`byronSlotsPerEpoch`, `shelleyFirstSlot`).

**Genuinely new (the work):**

1. **Byron** — block/EBB codec, OBFT + DELEG, genesis UTxO, bootstrap/AVVM
   witnessing, double-hash/CRC32/Base58/canonical-JSON, Byron→Shelley translation.
   *(Long pole #1 — a standalone milestone.)*
2. **TPraos** consensus — 11-field/2-VRF header, the two-seed VRF, overlay/`d`
   election, TPraos nonce evolution. *(Long pole #2 — the highest-risk line item.)*
3. **Plutus V1 + V2** — builtin sets, cost models, ScriptContext V1/V2. *(Gated on
   M5.)*
4. **Backward ledger deltas** — Shelley MIR/genesis-deleg certs + genesis-quorum
   witness; the 4 min-output formulas; Alonzo collateral ada-only; per-era TxOut/
   value/witness shapes. *(Coordinate with the rewards stream for the reward-formula
   era-gating — d-param/MIR/version-gated fixes.)*
5. **Boundary translations** — esp. Byron→Shelley (η₀, bootstrap rewrap) and
   Shelley→Allegra (AVVM cleanup).
6. **Replay engine + LedgerDB snapshotting** (restartable, fast).
7. **Genesis-scale storage** — off-heap offset index (ADR-0006).

**Synergy:** the all-era **decoders** built here are exactly what
[`bean-index` (ADR-0011)](../decisions/0011-bean-index-component.md) needs for full
queryable history (the digest §5 distinguishes *validated* history (this plan) from
*queryable* history (decoders only) — M8 produces both).

---

## 4. Architecture — extend the Era seam, sibling era modules

### 4.1 `Era` enum — add the backward eras
`network-protocols/.../era/Era.java` grows from `{CONWAY, DIJKSTRA}` to the full set
`{BYRON, SHELLEY, ALLEGRA, MARY, ALONZO, BABBAGE, CONWAY, DIJKSTRA}`, each with its
`(displayName, telescopeIndex, blockArm, protocolMajorLow, protocolMajorHigh,
codecsImplemented)`. `codecsImplemented` flips per era as its stage lands (the same
staging discipline M7.0 uses for Dijkstra). Byron's `blockArm == telescopeIndex == 0`
is the documented special case (arm 0, no arm 1).

### 4.2 Module shape (proposed; settled by the M8.0 ADR)
Dependencies flow **downward only** (enforced by `check-dependency-direction.sh`):

```
        cbor   crypto   crypto-ffi-sodium   crypto-ffi-secp/blst
          └───────┴── ledger-api  ◄── (NEW) Era registry + EraCodec + LedgerRules +
                          │             cross-era Value/Tx/State + Bootstrap seam
   ┌──────────┬──────────┼────────────┬────────────┐
ledger-byron ledger-shelley ledger-alonzo ledger-babbage ledger-conway
 (OBFT+DELEG  (Shelley+      (adds V1,     (adds V2,      (current)
  +genesis)    Allegra+Mary)  collateral)   ref-inputs)
                   │            │            │            │
plutus-uplc ◄──────┴────────────┴────────────┴────────────┘ (V1/V2/V3)
   consensus ◄── PraosHeaderValidator (have) + TPraosHeaderValidator (new) +
        │         ByronObftValidator (new); resolved by Era/protocol
   storage   ◄── ImmutableDb (genesis-scale) + LedgerDb (replay snapshots)
   network-protocols ── era-tag dispatch (M7.0, already era-agnostic)
   node-app  ── Bootstrap{snapshot|genesis|verify} + ReplayDriver + GenesisConfig
```

- **`ledger-api` (new):** the `EraCodec` facade, a `LedgerRules` interface, the
  cross-era value types, and the `Bootstrap` seam. (Decide in M8.0 whether the `Era`
  enum moves here from `network-protocols`.)
- **Granularity:** Allegra/Mary fold into `ledger-shelley` (thin deltas); Alonzo
  (Plutus/collateral) and Babbage (ref-inputs) own modules; `ledger-byron` wholly
  separate. Confirm in M8.0.
- **`consensus`** gains a **protocol dimension** resolved by era. Forge stays
  Praos-only — **bean never forges historical eras** (no use case).
- No genesis-sync module needs `--enable-native-access` beyond the existing
  allow-list.

### 4.3 Bootstrap + replay (`node-app`)
- `Bootstrap` (sealed): `SnapshotBootstrap` (existing turbodaedalus, refactored
  behind the seam), `GenesisBootstrap`, `VerifyBootstrap`.
- `ReplayDriver`: read blocks from `ImmutableDb` in order, resolve era from the
  registry, apply consensus + ledger rules, advance state; snapshot the `LedgerDb`
  every N blocks / at epoch boundaries so restart resumes.
- `GenesisConfig` loaders: Byron, Shelley, Alonzo, Conway genesis JSON per network,
  with pinned-hash verification (Byron uses canonical-JSON; Shelley η₀ hashes the
  raw bytes).

---

## 5. Quality gates (defined once, applied at every stage)

- **G-CODEC (rules 4, 8 — test-first).** Per era: positive **and** negative golden
  vectors for header/block/tx/pparams **decode + byte-exact roundtrip**, *ported*
  from upstream `cardano-ledger`/`ouroboros-consensus` (`Test/.../Examples.hs`,
  CDDL) — all Apache-2.0 (rule 3: study, don't transliterate). Pin the upstream
  commit.
- **G-CONSENSUS.** Per protocol: header-verification golden vectors (Byron OBFT
  delegate-sig chain + signing quota + DELEG; **TPraos 11-field/2-VRF + overlay/`d`**;
  Praos already gated) **and** a real header-chain link check over a live testnet
  range (every `prev_hash` matches; hashes equal the chain's points; EBB tag-prefix
  hashing exercised).
- **G-REPLAY (the keystone).** Replay the immutable DB across an era (or one era
  boundary) **bracketed by trusted snapshots**, then assert the resulting
  `NewEpochState` — **UTxO, rewards (`nesRu`), pool distr (`nesPd`), nonces, pparams,
  pots** — matches the end-bracket snapshot **field-for-field** (reuses
  `SnapshotLoader`). Brackets decouple eras.
- **G-REWARD.** Per epoch crossed: the reward update matches the snapshot's `nesRu`
  bit-exactly (bean does this for Conway; extend per era, protocol-version-gated).
- **G-PLUTUS (Alonzo+).** Phase-2 replay reproduces every historical tx's `is_valid`
  exactly, within budget. **Hard dependency on M5** (V1/V2/V3 conformance + exact
  cost models + secp256k1 native). Until then, testnet stages run **phase-1-only**
  with scripts deferred-authorized; the final byte-exact gate requires phase-2
  exactness from Alonzo onward.
- **G-ORACLE (soak).** Extend the soak harness
  ([m6-soak-crosscheck](../runbooks/m6-soak-crosscheck.md)): bean (genesis mode) vs
  a stock `cardano-node` on the same db — zero divergence on tip/pparams/utxo across
  N epochs **spanning era boundaries**.
- **G-PERF.** Replay throughput (blocks/s), peak heap, `ImmutableDb` index footprint
  — thresholds on the `benchmark` path. Mainnet catch-up must respect bean's
  small-footprint thesis (cardano-node is >24h; aim defensibly).
- **G-TURBO (regression).** The snapshot path's shipped in-node Mithril verification
  + live cross-check stays green at **every** stage.
- **G-RULES.** `make verify-rules` green throughout (native-access, dep-direction,
  license, docs-check, test-pairing). Every bug → `regression/Regression_<issue>_<slug>`
  first (rule 9).
- **G-RESEARCH (rule 11).** Byron and TPraos each get **≥2 independent passes
  reconciled in `lode/research/<topic>/REVIEW.md`** before any codec (highest
  novelty). The [genesis-sync digest](../research/genesis-sync/README.md) is the
  starting point, not the finish line.

---

## 6. Staged plan (M8.0 – M8.11)

> **Network targets, smallest-coverage-first** (confirm each network's genesis era +
> HF schedule in M8.0): **Preprod mirrors mainnet's full Byron→Conway sequence** in a
> compressed timeline → the first full-coverage contiguous target. Mainnet last
> (Byron epochs 0–207, ~13.5M blocks, ~215 GB, full phase-2). Preview likely starts
> post-Byron → a smaller smoke test if so.

### M8.0 — Decision, skeleton, fixtures *(no behaviour change)*
- **[ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md)** —
  supersede ADR-0004 **and** ADR-0013; record the three bootstrap modes, module
  shape, and that turbodaedalus stays. Update CLAUDE.md, `glossary.md`, `roadmap.md`,
  `comparison.md` (bean moves toward the cardano-node/Dingo row).
- **Module skeleton:** `ledger-api` + `Bootstrap` seam; refactor the snapshot path
  behind `SnapshotBootstrap` (pure refactor; G-TURBO green). Decide `Era`-enum home +
  module granularity.
- **Network genesis research:** per-network genesis era, HF epochs, genesis-file
  hashes, system start, k/f/epoch-length/`d`/`extraEntropy`.
- **Fixture tooling (gate enabler):** a `make` target + runbook to **generate
  per-era ledger snapshots** (the G-REPLAY brackets) from a synced archive
  `cardano-node` (`DebugEpochState` / `query ledger-state` across every era
  boundary) and to **port upstream golden vectors** per era. Document provenance in
  `lode/research/test-fixtures/`.
- **Gates:** G-RULES, G-TURBO. **DoD:** identical behaviour; seam + fixtures + ADR
  exist.

### M8.1 — Genesis-scale storage + immutable-DB ingestion
- Obtain the full immutable DB (Mithril cardano-db incremental, or block-fetch from
  peers) and **read/replay from it**. Decode **all on-disk era block encodings**
  (incl. Byron's nested chunk layout + EBBs). Move the offset index **off-heap**
  (ADR-0006) for ~13.5M blocks.
- `LedgerDb` **replay snapshots** (restartable).
- **Gates:** G-CODEC (block-envelope decode, all eras, structural), G-PERF
  (index footprint, iterate-all throughput), G-TURBO. **DoD:** read + iterate
  **every block** of the Preprod immutable DB genesis→tip; each block's hash equals
  its chain point; no ledger interpretation yet.

### M8.2 — Consensus header verification from genesis *(no ledger replay)*
- **G-RESEARCH** for Byron OBFT and TPraos (≥2 passes, REVIEW.md each).
- `ByronObftValidator`: EBB handling + **tag-prefix hashing**, genesis-delegation
  bimap, `slot mod numCoreNodes` issuer schedule, signing quota, Ed25519 block-sig,
  DELEG replay.
- `TPraosHeaderValidator`: **11-field/2-VRF** header, two-seed VRF (`seedEta`/
  `seedL`), **overlay/`d`** election, TPraos nonce evolution; reuse `LeaderElection`
  threshold.
- Wire both into `consensus` protocol-dispatch; Praos unchanged.
- **Gates:** G-CONSENSUS (golden vectors per protocol + full Preprod header-chain
  link genesis→tip; a mainnet **Byron** range), G-RULES, G-TURBO. **DoD:** bean
  verifies the **entire Preprod header chain** genesis→tip and confirms it leads to
  the trusted snapshot tip — *header provenance from genesis, no ledger yet*.

### M8.3 — Babbage ledger (≈ free off Conway) *(phase-1)*
- `ledger-babbage`: decode-leniency only (tx-body key 6 `update`, cert tags 5/6, no
  set-258 wrapper); **Praos header (reuse)**. Babbage→Conway translation (≈
  identity). Phase-2 deferred (G-PLUTUS at M8.9).
- **Gates:** G-CODEC, G-REPLAY (Babbage bracket, phase-1), G-REWARD, G-RULES,
  G-TURBO.

### M8.4 — Alonzo ledger + Plutus V1 *(phase-1, then phase-2)*
- `ledger-alonzo`: "Conway tx + **TPraos header**"; Alonzo genesis (cost models),
  `coinsPerUTxOWord`, collateral ada-only/no-return, two-phase validation. Alonzo→
  Babbage translation (incl. TPraos→Praos consensus switch at this boundary).
- **Plutus V1** in `plutus-uplc`: V1 builtins + cost model + TxInfo V1.
- **Gates:** G-CODEC, G-REPLAY (Alonzo bracket, phase-1), G-REWARD, then **G-PLUTUS
  (V1)** when M5 allows, G-RULES, G-TURBO.

### M8.5 — Mary ledger (multi-asset back-port) *(phase-1)*
- `ledger-shelley` (Mary): Mary `Value`/mint back-ported from Conway. TPraos. Mary→
  Alonzo translation.
- **Gates:** G-CODEC, G-REPLAY (Mary bracket), G-REWARD, G-RULES, G-TURBO.

### M8.6 — Allegra ledger (timelocks) + AVVM cleanup *(phase-1)*
- `ledger-shelley` (Allegra): timelocks, validity intervals, no tokens. TPraos.
  **Shelley→Allegra AVVM cleanup** (`returnRedeemAddrsToReserves`, whole-UTxO
  partition).
- **Gates:** G-CODEC, G-REPLAY (Allegra bracket — must reproduce the AVVM-cleanup
  reserves delta), G-REWARD, G-RULES, G-TURBO.

### M8.7 — Shelley ledger + staking/rewards/epoch base *(long pole)*
- `ledger-shelley` (Shelley): Shelley block (smaller envelope), tx, addresses,
  positional pparams; full STS (UTXO/UTXOW/DELEG/POOL/PPUP); **MIR + genesis-deleg
  certs (tags 5/6) + genesis-quorum witness rule**; `d`/`extraEntropy`; Shelley epoch
  boundary (SNAP/POOLREAP/reward update). TPraos. Shelley→Allegra below it.
- **Reward era-gating** (coordinate with the rewards stream): protocol-version-gated
  reward-calc, parameterised back from Conway.
- **Gates:** G-CODEC, **G-REWARD across the earliest epochs (highest risk)**,
  G-REPLAY (Shelley bracket), G-RULES, G-TURBO.

### M8.8 — Byron ledger + genesis UTxO + Byron→Shelley *(deepest long pole)*
- `ledger-byron`: MainBlock/EBB body, Byron tx + **bootstrap/AVVM witness
  verification** (reconstruct the Byron address via `Blake2b224(SHA3-256)`/CRC32/
  Base58, match the input), Byron UTXO + update system, DELEG.
- **Genesis UTxO:** AVVM + bootstrap balances from Byron genesis (canonical-JSON
  hash).
- **Byron→Shelley translation:** bootstrap-address rewrap; **η₀ =
  `Blake2b256(shelley-genesis.json bytes)`**; slot length 20s→1s; EBBs stop.
- **Gates:** G-CODEC (Byron + EBB, positive/negative), G-REPLAY (genesis→first
  Shelley snapshot bracket), G-RULES, G-TURBO.

### M8.9 — Plutus V2 + phase-2-exact replay (Alonzo→Conway)
- **Plutus V2**: V2 builtins + cost model + TxInfo V2.
- Turn on **G-PLUTUS**: phase-2 replay reproduces every historical `is_valid`.
  **Hard dependency on M5 completion.**
- **Gates:** G-PLUTUS (Preprod, all script eras), G-REPLAY (brackets re-run *with*
  phase-2), G-RULES, G-TURBO.

### M8.10 — Contiguous Preprod genesis→tip replay *(first true "from genesis")*
- Chain all eras + all boundary translations. `GenesisBootstrap` + `ReplayDriver`
  reproduce the latest Preprod **Conway** snapshot field-for-field, trusting only
  genesis. Ship the three bootstrap modes selectable in `FullNodeMain`; `verify`
  cross-checks a snapshot against genesis replay.
- **Gates:** **G-REPLAY (full Preprod genesis→tip)**, G-PLUTUS, G-ORACLE (soak
  spanning every boundary), G-PERF, G-RULES, G-TURBO. **DoD:**
  `make node BOOTSTRAP=genesis NETWORK=preprod` reproduces the trusted snapshot from
  genesis; soak zero-divergence.

### M8.11 — Mainnet from genesis *(scale + Byron history + full phase-2)*
- Replay mainnet genesis→tip: Byron epochs 0–207, full UTxO growth, every historical
  Plutus script within budget, all reward epochs. Harden G-PERF (catch-up wall-clock,
  off-heap index/UTxO via ADR-0006), rollback/k across boundaries, restart-from-
  replay-snapshot.
- **Gates:** **G-REPLAY (mainnet genesis→tip == mainnet Mithril snapshot, field/byte-
  exact)**, G-PLUTUS (all mainnet scripts), G-ORACLE (long soak), G-PERF, G-RULES,
  G-TURBO. **DoD:** bean syncs mainnet from genesis, trustlessly; its state matches
  an independent snapshot; turbodaedalus still the default fast path.

---

## 7. Sequencing & de-risking rationale

- **Snapshot = oracle.** Every ledger stage is gated by G-REPLAY against trusted
  snapshots — which *is* the `verify` bootstrap mode. This is why the project is
  tractable: each era is provable in isolation.
- **Per-era-boundary brackets decouple eras.** M8.3–M8.8 can proceed in any order;
  we go **backward from Babbage** (max reuse off Conway), saving the deepest poles
  (Shelley rewards, Byron) for when the pattern is established.
- **Consensus before ledger.** M8.2 verifies the *header* chain from genesis (cheap
  vs. full replay), delivers standalone value (header provenance), and de-risks
  Byron/TPraos first.
- **Testnets before mainnet.** Preprod (full era coverage, small data) is the
  contiguous target (M8.10) before mainnet's Byron history + scale + full phase-2
  (M8.11).
- **Phase-1 before phase-2-exact.** Scripts deferred-authorized on testnet stages
  until M8.9 (when M5 is complete), then brackets re-run with scripts on.
- **turbodaedalus never regresses** (G-TURBO every stage).

## 8. Dependencies, risks, discipline

- **Hard dependency on M5 (phase-2)** for byte-exact replay from Alonzo onward.
  Coordinate with the phase-2 stream.
- **Reward formula is protocol-version-sensitive.** Coordinate with the rewards
  stream (owner of `Rewards*`).
- **Byron is a second node** (~20k LOC upstream). Highest novelty → G-RESEARCH (≥2
  passes) first; treat as its own sub-project / milestone.
- **TPraos is the highest-risk single line item** — a new protocol (header + 2-VRF +
  overlay/`d`), not a delta. Pin golden headers from each TPraos era.
- **Scale (mainnet)** — ~13.5M blocks / ~215 GB / millions of UTxO + full historical
  phase-2 compute → ADR-0006 off-heap + a real G-PERF budget.
- **In-flux / stale-checkout discipline** — re-pull CDDL/source from upstream master
  before each codec; pin commits; positive + negative golden vectors (rules 4/8).
- **Digest corrections to honour** (don't repeat): η₀ hashes the shelley-genesis
  bytes (not the last Byron header); the GDD rule is *not* a literal "2161-block
  window"; the "4–6× faster Mithril" figure is unconfirmed (use ">24h vs <30min").
- **GDD caveat** — trustless *from-genesis-against-untrusted-peers* (Ouroboros
  Genesis) is being rolled out, not universal; M8 gives trustless *state derivation*
  but still relies on trusted bootstrap peers for *chain delivery* (out of scope to
  fix here).
- **No new native crypto** — re-confirmed; Byron's SHA3-256/canonical-JSON/Base58
  are library/pure-Java. Rule 10 safe.
- **Forging stays Conway/Dijkstra-only** — bean never forges historical eras.

## 9. Open questions / decisions for the M8.0 ADR

- **Module granularity** — `ledger-shelley` covering Shelley/Allegra/Mary as
  variants vs. separate modules; `ledger-api` home; where the `Era` enum lives.
- **Network first target** — **partially resolved (M8.0c):** Preview's
  `shelley-genesis.json` declares `protocolVersion.major = 6` (Alonzo) vs mainnet's 2
  (Shelley) — but that is the *Shelley-fork* version, **not** the chain's genesis era
  (mainnet declares 2 yet its genesis is Byron, verified). Whether Preview/Preprod
  carry a Byron prefix needs each network's **byron-genesis + HF schedule** (still
  TODO). Preview's high start-version makes it the likely era-truncated smoke test;
  **Preprod** the first full-coverage contiguous gate.
- **Byron verification depth** — full OBFT (delegate chain + quota + DELEG) from day
  one vs. staged. Recommend full (headers are cheap; it's the trust foundation).
- **Replay-snapshot cadence** — `LedgerDb` snapshot frequency; reuse Mithril
  snapshots as replay restart points.
- **bean-index synergy** — share the all-era decoders with `bean-index` (ADR-0011)
  so *queryable* history and *validated* history are one decoder set, two consumers.
- **Phase-2 testnet policy** — scripts deferred-authorized until M8.9, or block each
  Alonzo+ stage on its Plutus version.

## 10. Progress log

The foundation (M8.0) and the first grounded Byron primitives have landed —
behaviour-preserving, each pinned to a canonical golden vector, all gates green
(`verify-rules`: dep-direction, native-access, license, docs-check). Sequenced
bottom-up because the byte-level era codecs + consensus (the bulk of M8.1–M8.11) are
**gated on porting upstream golden-vector corpora and generating per-era ledger
snapshots** (the G-CODEC/G-CONSENSUS/G-REPLAY fixtures, M8.0d) — built, not
fabricated.

| Step | What landed | Vector / proof |
|---|---|---|
| **M8.0a** | `Era` registry extended backward (`BYRON…BABBAGE`, `codecsImplemented=false`) — recognised + named on the wire, still gated out of decoding | behaviour-preserving; decode sites filter on `codecsImplemented`; `EraTest` |
| **M8.0b** | new `ledger-api` module + `BootstrapMode {SNAPSHOT,GENESIS,VERIFY}` seam (ADR-0018); `defaultMode()==SNAPSHOT` keeps turbodaedalus the default | `BootstrapModeTest` (flag parse, default, negatives) |
| **M8.0c** | `node-app/genesis/ShelleyGenesis` config parser (clock + consensus constants; `protocolVersionEra()` via M8.0a) | real Preview `shelley-genesis.json` fixture; scalars cross-check bean's constants |
| **M8.0d** | fixture-generation [runbook](../runbooks/genesis-sync-fixtures.md) + first vendored real-block slice (Preview chunk-0 Alonzo blocks) | local synced Preview node DB |
| **M8.1** | `node-app/replay/ImmutableChunk` — iterate a cardano-node ImmutableDB chunk into era-tagged blocks | real Preview chunk-0 slice; concat==chunk byte-exact round-trip |
| **M8.2 seam** | `consensus/ConsensusProtocol` — exhaustive `Era`→{OBFT, TPraos, Praos}; `implemented()`=Praos only | digest §3; `ConsensusProtocolTest` (Vasil boundary, per-era) |
| **M8.2 (TPraos hdr)** | `consensus/TPraosHeader` — decode the 15-field/two-VRF-cert header (vs Praos's 10) | real Preview Alonzo headers; **chain link** `block1.prevHash == Blake2b256(block0 header)` verified |
| **M8.3/4 (block body)** | `consensus/SegwitBlock` — decode `[arm,[header,seg…]]` + recompute the segwit body hash | real Preview Alonzo block; **recomputed bodyHash == header's `blockBodyHash`** |
| **M8.2/3 (Praos hdr)** | `consensus/PraosHeader` — decode the 10-field/single-VRF Praos header (Babbage→Conway/Dijkstra) | real Preview Conway header + block; bodyHash==header commitment; rejects TPraos |
| **M8.1/2 (chain spine)** | `node/replay/ChainIntegrity` — body-hash + `prevHash==Blake2b256(prev header)`, **era-dispatched TPraos+Praos** | real Preview Alonzo run + a real Conway block verified; broken-link detected |
| **M8.1/2 (full-chain IT)** | `PreviewChainSpineIT` — read real `.chunk` files in order, verify the spine end-to-end | **21,616 real Preview blocks across 100 chunks** verified (opt-in vs a synced node DB) |
| **M8.2 (overlay leadership)** | `OverlayLeadership` — membership + the **exact** `classifyOverlaySlot` slot→delegate schedule (`d=1`) | real Preview blocks at slots 0/20/40: issuer == the scheduled overlay delegate |
| **M8.0c/8.8 (genesis UTxO)** | `ByronGenesis` — the from-genesis initial-UTxO source (`nonAvvmBalances`; `avvmDistr` deferred) | real Preview byron-genesis: 8 funded addrs all CRC-valid; total 30e15 < 45e15 max |
| **M8.2 (TPraos authorship)** | `TPraosHeaderVerify` — opcert (cold→hot) + KES signature over the bhbody, reusing `OperationalCert`+`Sum6Kes` | real Preview Alonzo headers' opcert+KES **verify**; tampered header rejected |
| **M8.2 (TPraos VRF from genesis)** | `TPraosVrf` — two-seed (`seedEta`/`seedL`) `mkSeed` + `SodiumVrf` verify of the nonce + leader VRF; **η₀ = Blake2b256(raw shelley-genesis bytes)** (ouroboros-consensus) | real Preview slot-0 + slot-20 **Alonzo** headers: both VRFs **verify** against η₀ (`363498d1…`); wrong/neutral nonce rejected. The earlier "not derivable" finding was a fixture-vs-config preimage bug |
| **M8.2 (VRF lottery — WHOLE CHAIN)** | `GenesisVrfReplay` — reconstruct the epoch nonce from η₀ (era-aware contribution + era-dependent freeze: 3k/f TPraos+Babbage, 4k/f Conway, erratum 17.3) and verify every block's VRF (TPraos two-seed / Praos single) | **all 4,367,141 Preview blocks verify from genesis** (13,012 TPraos + 4,354,129 Praos), Alonzo→Babbage→Conway, zero failures. `GenesisVrfReplayTest` (epoch-0 + wrong-η₀ reject) + `PreviewGenesisVrfIT` (25,932 blocks/120 chunks crossing TPraos→Praos; full-chain offline) |
| **M8.6–M8.8 (Shelley/Allegra/Mary VRF)** | same `GenesisVrfReplay` on the real **preprod** chain (Byron-prefix; `EpochBoundaries`/`EpochSchedule.forMagic(1)` for the Byron slot offset) — the pre-Alonzo TPraos eras Preview lacks | preprod Shelley η₀ = `162d29c4…` cracked; **Shelley 21,599 + Allegra 21,598 + Mary 21,660 block VRFs verify from genesis** (`PreprodGenesisVrfIT`, opt-in on a preprod DB; genesis vendored). Data via Mithril (`make snapshot-mithril-client NET=preprod`) |
| **M8.3 (genesis UTxO)** | `GenesisUtxo` — initial UTxO from byron-genesis; TxId=Blake2b256(addr CBOR)@0 (upstream `fromBalances`) | real Preview: 8 entries, 30e15, deterministic distinct TxIns; end-to-end via the replay gate |
| **M8.3/4 (apply)** | `UtxoReplay.applyBlock` — per-block UTxO state transition (consume inputs, produce `(txId,i)`→output), reusing `ConwayTx.decodeBodies` | real 1-tx Preview Conway block: inputs consumed, outputs produced; empty block no-op |
| **M8.4 (cross-era apply)** | same `applyBlock`, proven across the TPraos→Praos era boundary — Alonzo's legacy `[addr,value]` output form decodes + replays, not just Conway's map form | real 1-tx Preview **Alonzo** block (arm 5, chunk 0): pinned input/txId/29B-enterprise-output/coin; input consumed, legacy output produced, unrelated entry untouched |
| **M8.3↔4↔10 (genesis→replay link)** | the genesis UTxO + `applyBlock` compose end-to-end: the **first on-chain tx spends a derived genesis TxIn** with exact ADA conservation — proving `Blake2b256(addr CBOR)@0` correct by *spending* it, not just hashing | real Preview byron-genesis + chunk-0 Alonzo faucet-split: input `4843cf2e…#0` == the whole-supply genesis TxIn; 30e15 == Σ outputs + fee (200000); genesis UTxO consumed, output produced |
| **M8.4 (era-agnostic projection)** | `ConwayTx.bodyInputs` (lenient input accessor — tolerates Alonzo/Babbage key 6 `update`; collapses pre-Conway duplicate inputs, mirroring `decodeSet` vs Conway's TX-14 `decodeSetEnforceNoDuplicates`) + `UtxoProjection` (era-agnostic UTxO delta: inputs/outputs only, **phase-2 `isValid`/collateral** — invalid txs consume collateral (key 13) + emit the collateral-return at TxIx=#outputs, not their regular i/o) | real Alonzo *update* block the strict decoder rejects; real Babbage phase-2-invalid block (collateral consumed, not inputs); duplicate-input case from chunk 11754 collapses |
| **M8.10 (contiguous replay — FULL CHAIN)** | `PreviewGenesisReplayIT` — replay the UTxO *contiguously from genesis* over the real ImmutableDB via the `UtxoProjection` rules, threaded per-tx (intra-block spends resolve); the **no-dangling-input invariant** | **whole Preview chain: 4,367,141 blocks / 6,604,025 txs (237 phase-2-invalid) / 22,020,808 inputs — 0 dangling**, Alonzo→Babbage→Conway, from the genesis UTxO (opt-in on the DB; default window 500 chunks ≈ 101k blocks in-test). The earlier key-6 bound is **resolved** |
| **M8.10 (snapshot gate — PASSES)** | replay to a snapshot's slot, compare bean's UTxO domain vs **cardano-node's own ledger snapshot** (`SnapshotUtxo.forEachLiveOutput`) — [genesis-replay-snapshot-crosscheck](../research/ledger/genesis-replay-snapshot-crosscheck.md) | at slot 114399982: **MISSING=0** — bean reconstructs cardano-node's **entire** 3,064,929-entry UTxO domain exactly; the only diff was 7 zero-coin byron-genesis placeholders (not real UTxOs) — now **filtered** by `GenesisUtxo` so the domains are identical. (The 846/3M `decodeMultiAsset` failures in the value tally were investigated — **not a bug**: Conway correctly rejects 0-quantity output assets; they're real *Babbage* outputs bean never decodes in production. Doc'd in the cross-check + `decodeMultiAsset` javadoc.) |
| **M8.8 fdn** | new `ledger-byron` module + `Base58` codec | canonical Bitcoin `base58_encode_decode.json` KATs |
| **M8.8 fdn** | `crypto/Sha3` (SHA3-256) — Byron address-root hash (`Blake2b224(SHA3-256(·))`) | NIST FIPS-202 KATs (`""`, `"abc"`) |
| **M8.8 fdn** | `ByronAddress` decode **+ encode** (CIP-0019 envelope), CRC32-validated | real Yoroi mainnet + Daedalus testnet addresses; CRC self-validates; component re-encode reproduces wire bytes |
| **M8.5 (Byron block decode + hash)** | `ByronBlock.decode` — the pre-Shelley non-segwit `[tag, [header,body,extra]]` form (EBB tag 0 / main tag 1); header → protocolMagic, prevHash, epoch, slot, issuer pubkey; **block hash = `Blake2b256(CBOR [tag, header])`** | real **preprod** Byron blocks (chunk 0): genesis EBB + first main blocks decode; **chain links across EBB→main** (each `prevHash` == computed predecessor hash) — full Byron range via `PreprodByronChainIT` (1 EBB + 45 main) |
| **M8.5 #2 fdn (Byron tx decode)** | `ByronTx.decodeBlockTxs` — Byron `tx = [[+txin],[+txout],attrs]` from the block body's `txPayload` (indefinite-CBOR aware); inputs (`[0,#6.24(cbor[txid,idx])]`), outputs (`[address,coin]`), **TxId = Blake2b256(verbatim tx)** | real **mainnet** Byron blocks (1-tx + 3-tx, coins pinned); TxId rule proven by **990,861/1,004,275 inputs resolving** across mainnet chunks 0–60. AVVM genesis + UTxO replay now landed (next row); Byron witness/fee is the remaining #2 layer |
| **M8.5 #1 (Byron OBFT — COMPLETE)** | `ByronObft.verify` — full OBFT: (a) delegate block sig (`toSign=0x85‖header bytes`, `SignBlock(issuerVK)` tag, `Ed25519(delegateXPub[0:32])`); (b) heavyweight cert (`issuer` signs `0x0a‖CBOR(magic)‖CBOR_bstr("00"‖delegateXPub‖CBOR(epoch))`); (c) issuer is a genesis delegate (`Blake2b224(SHA3-256(CBOR(xpub)))` ∈ bootStakeholders); (d) round-robin slot leader (sorted genesis hashes[absSlot mod N], per PBFT `n mod numCoreNodes`) | all four checks **verify** on real preprod main blocks; EBB unsigned; wrong magic + wrong leader order rejected. Every signature/hash/schedule cracked + confirmed against the real chain. **Goal #1 done** |
| **M8.5 #2 (Byron AVVM genesis UTxO + UTxO replay)** | `ByronGenesisUtxo` — AVVM redeem-address derivation: `Address'=[2,[2,bstr32(pk)],{}]` → `root=Blake2b224(SHA3-256)` → CRC-protected `[#6.24(...),crc32]`; **genesis TxId = `Blake2b256(redeem-address-CBOR)`** (cardano-ledger `serializeCborHash`). Wired into `GenesisUtxo.fromByronGenesis` (mainnet `avvmDistr`) + `ByronGenesis.avvmDistr`. `ByronUtxoReplay` — fold Byron blocks over the UTxO set (consume inputs, produce outputs), enforcing **no-dangling** + value-conservation (fees) | seeding the **14,505 mainnet AVVM** genesis outputs and replaying **every Byron tx in the full Byron era (chunks 0–207, 2,400,911 txs) ⇒ 0 dangling inputs**, 729,941 live outputs (`MainnetByronUtxoReplayIT`, opt-in). First two AVVM TxIds pinned as a unit test |
| **M8.5 #2 (Byron witness validation — UTXOW)** | `ByronWitness` — Byron tx-input witness (`VKWitness` tag 0 / `RedeemWitness` tag 2). **Signature**: `Ed25519` over `signTag(0x01/0x02)‖CBOR(magic)‖CBOR(Hash txId)` (`CBOR(Hash)=0x5820‖txid`); key = XPub[0:32] (VK) / redeem key (redeem). **Binding**: `derivedAddressRoot(attrs)=Blake2b224(SHA3-256([addrType,[tag,key],attrs]))` must equal the spent output's root+type. `ByronTx` now decodes the parallel witness list | full **validating** replay over real mainnet: **532,160 witnessed inputs — every signature verifies AND every key owns its spent address** (sigBad=0, bindBad=0; `MainnetByronWitnessIT`, opt-in). Crack confirmed 22,247/22,247 sigs on chunks 0–3. **Goal #2 (Byron ledger) complete** |
| **#3 (multi-era UTXOW — witness layer)** | The vkey-witness UTXOW rule is **era-independent**: Shelley→Conway a vkey witness signs `txId = Blake2b256(tx body)`. `Witnessing.vkeyWitnessesValid(txId, ws)` (new txid-based overload) validates any era given the tx id + decoded witness set; the segwit block layout (`[header, bodies[], witnessSets[], …]`) is era-identical, so body=seg 1 / witnesses=seg 2 regardless of era (header skipped) | `MultiEraWitnessIT` (opt-in): **151,816 transactions across all six segwit eras — 0 invalid witnesses** (Shelley 15,167 · Allegra 1,580 · Mary 20,057 · Alonzo 25,388 · Babbage 53,981 · Conway 35,643). bean's `decodeWitnessSets` is era-stable. Era-aware **value** decode (pre-Conway zero-amount assets/mints) + per-era fees/scripts are the next #3 layers |
| **#3 (multi-era tx-body decode)** | `ConwayTx.decodeBody(body, preConway)` — pre-Conway eras (Shelley→Babbage) used `decodeWord64`/`decodeSet`/the `update` field, so real blocks carry shapes Conway rejects. With `preConway=true` the decoder: **prunes** 0-quantity multi-asset/mint amounts (Conway's `decodePositiveCoin`/`nonZeroInt64` reject them), **dedupes** duplicate `set` inputs (Conway's `decodeSetEnforceNoDuplicates` rejects, TX-14), and **skips** body key 6 `update` (removed in Conway). Default (`false`) stays Conway-strict | bean now decodes **every** mainnet block in every era: broad scan **3,260,438 txs across all 6 eras, 0 decode failures** (Shelley 26,404 · Allegra 38,425 · Mary 216,062 · Alonzo 1,021,292 · Babbage 1,255,089 · Conway 703,166). Unit tests pin lenient-pre-Conway vs strict-Conway for all three deltas; full Conway suite still green. Per-era **fees/scripts** + value-conservation replay are the next #3 layers |
| **#3 (multi-era value conservation)** | `ValueConservation` — pure ADA preservation: `consumed = Σin + withdrawals + keyDereg·keyDeposit + explicitRefunds`; `produced = Σout + fee + keyReg·keyDeposit + explicitDeposits + donation` (era-independent via the `keyDeposit` param: pre-Conway implicit, Conway explicit; pool-reg excluded — deposit needs pool state). Plus cert-decode era-awareness: `decodeCertificates(…, preConway)` accepts pre-Conway tags **5** (`genesis_key_delegation`) + **6** (`move_instantaneous_rewards`), rejected in Conway | value-carrying windowed replay over real mainnet (phase-2 isValid/collateral handled): **1,797,258 transactions conserve value exactly, 0 violations** (Shelley 41,095 · Mary 219,955 · Babbage 510,905 · Conway 1,025,303; `MultiEraConservationIT`). Unit tests pin the equation + the deposit term + cert tags 5/6. Native scripts + full from-genesis value-carrying orchestration are next |
| **#3 (multi-era native scripts)** | bean's `NativeScript` (sig/all/any/mOf + `invalid_before`/`invalid_hereafter` timelocks; hash `Blake2b224(0x00‖cbor)`) + iterative `satisfied(signers, validityStart, validityEnd)` is **era-independent** (multisig from Shelley, timelocks from Allegra) — no change needed, only verification | `MultiEraNativeScriptIT` (opt-in): every on-chain native script in a tx's witness set is satisfied by that tx's signers + validity interval — **10,250 native scripts across Mary/Alonzo/Babbage/Conway, 0 unsatisfied**. **#3 validation surface (witnesses · era-aware decode · value conservation · native scripts) now verified across all eras.** The remaining #3/#5 work is the full from-genesis value-carrying orchestration |
| **#5 (unified validating replay engine)** | `MultiEraReplay` — the segwit-era orchestration: one value-carrying UTxO pass that, per tx, decodes era-aware, validates **vkey witnesses** (over the tx id) **and** checks **value conservation** while applying the UTxO transition (phase-2 isValid/collateral handled like `UtxoProjection`). The integration of the piecewise-verified components into the from-genesis replay engine (segwit complement to `ByronUtxoReplay`) | `MultiEraReplayIT` (opt-in): one pass over real mainnet windows (Shelley/Babbage/Conway) — **420,092 transactions applied, 0 witness violations, 0 conservation violations** (275,549 conservation-checked). The remaining #5 work is wiring Byron→Shelley UTxO carry + full-chain scale/speed (off-heap UTxO, parallel validation) |
| **#5 (from-genesis replay — Byron→Shelley boundary)** | `MultiEraReplay` now handles **Byron** blocks too (one shared `(txId,index)→coin` UTxO): seed the AVVM genesis, replay Byron (consume/produce, no-dangling), then the same engine validates the segwit eras — Byron outputs carry across the era boundary so a Shelley tx spends a Byron-era output. `seedByronAvvm`/`applyByronBlock` added | `GenesisToShelleyReplayIT` (opt-in): from the **14,505 AVVM genesis** outputs, replay the **whole Byron era (2,400,911 txs)** and into **Shelley (31,042 txs)** in one engine — **0 dangling across the boundary, 0 witness violations, 0 conservation violations** (30,229 Shelley txs conserved). The literal from-genesis validating sync, demonstrated. Remaining: extend the segwit replay to the tip at scale + speed (off-heap UTxO, parallel witness verify) and live phase-2 enforcement (§9.2) |
| **#5 (runnable from-genesis validator)** | `GenesisReplayMain` + `make genesis-replay IMMUTABLE=… GENESIS=… [CHUNKS=N]` — drives `MultiEraReplay` over a local ImmutableDB from the AVVM genesis, reporting per-era progress, throughput, and any dangling/witness/conservation violation; **exits non-zero on any violation** (a from-genesis validation gate). Parallel per-block witness verification (`allVkeyWitnessesValid`) toward turbo speed | smoke-run: 20 Byron chunks, **198,886 txs, 0 violations, 8,880 tx/s, "OK — validated from genesis"**. The capability is now operable end-to-end; reaching the tip is a long run (Ed25519 over ~50M txs) — the remaining lever is speed (off-heap UTxO + wider parallelism) |
| **#5 (Daedalus-turbo speed — Ed25519 + batching)** | Profiled: **witness verification = 76%** of replay time (decode 20%, UTxO+conservation 5%). Two levers: (a) `SodiumEd25519` reuses **per-thread native buffers** — the per-call `Arena` alloc had eaten libsodium's edge (1.2×→**3.4× single-thread** over BouncyCastle); (b) `MultiEraReplay.applyBlocks` verifies a **whole chunk's** witnesses in one parallel batch (per-block ~100-witness batches don't saturate cores; a chunk's ~39k do — **31.5k verifies/s on 8 cores**). `GenesisReplayMain` installs the libsodium backend + batches per chunk | witness-heavy Babbage window: **4,011 → 12,701 tx/s = 3.2×**, 0 violations. Then **parallel per-chunk decode** (the 2nd cost ~20%, pure+independent per block; `applyBlocks` decodes via `parallelStream`, order preserved): **→ 14,118 tx/s = 3.5×**, still 0 violations (correctness preserved — `MultiEraReplayIT` + crypto-ffi-sodium tests green). The full genesis→tip replay now projects to **~1 h** — the turbo target. Remaining lever: off-heap UTxO for the live node (a one-shot replay holds the ~10M-entry tip UTxO on-heap fine) |
| **#5 (FULL genesis→tip validating sync — ACHIEVED)** | One `make genesis-replay` over **all 8,803 mainnet chunks**, genesis→tip, every era (Byron→…→Conway), with the turbo engine | **121,759,698 transactions validated in 2 h 29 m @ 13,598 tx/s — dangling=0, witness=0** across all 121.8M txs; live UTxO 11.1M on-heap (16 GB). Speed ~**3.4×** over the BouncyCastle/per-block baseline (~8.5 h → 2.5 h); the ~1 h projection was optimistic — turbo's full ~1 h needs more cores/further work. **The full replay found a real bug**: `ValueConservation` omitted Conway **governance proposal deposits** (body key 20) → 83 false conservation outliers (the *only* non-zero metric); **fixed** (produced += Σ proposal deposit), unit-tested (`ValueConservationTest`). Re-run with the fix expected to give conservation=0 |
| **M8.2 (σ — pool retirement at the boundary)** | `LedgerState` now reaps retired pools at the epoch boundary (cardano-ledger's POOLREAP): a pool-retirement cert schedules the drop in `pendingRetirements`; `tickEpoch` removes the pool from `registeredPools`+`poolParams` (each with reorg undo) so it falls out of `poolDistributionForEpoch` (the σ source the leader-threshold check reads) — a (re-)registration before then cancels it. Previously retirements were decoded but ignored, so a retired pool kept a **stale σ forever** — a real σ-correctness bug for a from-genesis stake distribution. A prerequisite of "wiring the stake snapshot" (the last M8.2 sub-piece) | `LedgerStateTest`: drop-at-boundary (leads e302, retires effective e303, gone from pd(303)), re-registration cancels a pending retirement, rollback restores a reaped pool; full ledger-conway suite green |
| **#26 (net sync — Byron→Shelley header point)** | `EraHeaderPoint.fromNs8Header` now maps the ns8 **header** era to the cardanoBlock **arm** (`+1`): the header telescope keeps Byron as one arm 0 (segwit 1..6) but `fromSegwitHeader`/`ChainStore` use the block arm that splits Byron EBB=0/main=1 (segwit 2..7), so Shelley (header era 1) tripped the Byron guard. Crashed a live mainnet run at the boundary after 26 min / 7.6 GB; fixed + **proven live** (resumed past 7.6 GB into Shelley, 0 errors) | `Regression_ns8_segwit_header_arm_offset` (synthetic ns8 Shelley/Alonzo/Conway headers); live mainnet cross-boundary resume |
| **#26 (net sync — PeerSharing IPv4 byte order)** | `PeerSharing` now byte-swaps the IPv4 `peerAddress` word at the wire codec (decode **and** encode). cardano encodes it from `Network.Socket`'s network-order `HostAddress`, so on the little-endian hosts relays run on the CBOR Word32 carries the octets reversed; bean read it big-endian → **every discovered peer unreachable**, so P2P discovery was effectively dead (only operator seeds worked, capping the sync at ~2 connections / ~7 MB/s). Live proof: 8/10 sampled discovered peers connected only when octet-reversed (`172.105.187.96` etc. are live relays). The symmetric fix also stops bean's responder poisoning others' peer sets. IPv6 unaffected (network-order words, no scalar htonl) | `Regression_peersharing_ipv4_octet_order` (wire 0x60BB69AC → 172.105.187.96); two `PeerSharingCodecTest` goldens corrected (owner-approved) — every prior test was a symmetric round-trip that never pinned the byte order |
| **#28 (net sync — resume)** | `FromGenesisSync` resumes the ChainSync header stream at the stored **tip** (`ChainStore.resumePoint`), not `Point.ORIGIN`, and `ChainStore` numbers the next append from `tip.blockNo()+1` (not `db.size()`). Before, every restart re-streamed from genesis and re-appended stored blocks; their dup hashes froze `size()` below the tip → next restart crashed `out-of-order append`. Now a restart continues + survives a hard kill (each unit `db.sync()`'d) | `ChainStoreTest` (resumePoint, nextBlockNo desync regression), `FromGenesisSyncTest` (resumeIntersect); proven live (resumed 16→27 GB across restarts) |
| **#29 (net sync — toward linespeed; bottleneck map)** | Instrumented the sync (`[sync-mon]`: blk/s + queue depths). **Two regimes, measured on mainnet:** Byron (tiny ~700 B blocks) is **header-bound** — one ChainSync stream ~5–7k pts/s, fetch idle (`unitQueue=0`), ~5 MB/s; a sequential-protocol limit no fetch parallelism fixes. Shelley+ (big 10–90 KB blocks, ~95% of bytes) is **store-bound** — fetch outran a store that applied one 1000-block unit at a time on ~2/12 cores (`reorder` full, `inFlight` drained). So "more connections" only helps once the store keeps up | `[sync-mon]` signatures; CPU/iowait via top |
| **#29 (net sync — linespeed levers)** | Four fixes, all live-validated: (1) **self-healing fetch pool** — N slots reconnect from the (178-peer, post-byte-order-fix) pool on drop/stall; (2) **self-healing header** — reconnects + re-intersects at the last produced point on a relay reset (was a fatal `mux channel 2 closed`); (3) **batch-drain store** — drain all contiguous ready units into one `MultiEraReplay` batch (big parallel decode+verify, one fsync/drain); (4) **parallel per-block header hash** in the store. Store CPU 2→4.3+ cores; sustained **~44 MB/s on a CONTENDED box** (a co-tenant GHC bisect held ~half the 12 cores), store-bound at the remaining cores → proportionally higher on a quiet box. Survives relay churn (header reconnect handled, `SYNC_EXIT=0`). Remaining serial floor: the in-order UTxO fold; Byron needs the **daedalus-turbo path** (bulk compressed chunk download over HTTP, bypassing the mini-protocols, + all-core validation — bean already has `ImmutableChunk`+`MultiEraReplay`+Mithril) for true linespeed | `[sync-mon]` + db-growth over 240 s; commits `502a5647`/`5b6489ac`/`337587ae`/`9fd76fb8` |
| **#29 (net sync — full store parallelism)** | After the four fixes, deep Conway was still store-bound at ~51 MB/s / **1 core** — the dominant cost is now witness verify + the serial UTxO fold. Two more levers: (5) **ed25519-dalek batch verify** wired into the network sync (was per-verify; the from-genesis sync is settled history so the cofactored batch is sound) — store CPU 2.4→1.4 cores, bottleneck moved off verify; (6) **value-conservation parallelized** (pure fn of resolved-coin + tx, split from the serial mutation); (7) **sharded UTxO fold** — the map is split into 16 tx-id-keyed shards (`ShardedCoinUtxoMap`) and an all-segwit batch folds one thread per shard, each applying its keys' ops in chain order (correct: an output and every input spending it share a shard ⇒ all spend-deps intra-shard; bit-equivalent to serial). This parallelizes the last serial stage — the cache-miss-bound map probes now run across cores. Now **every** store stage is parallel (decode, verify, hash, conservation, fold) and the network consistently outruns it (`unitQueue=0`). Per-core scaling (~10–14 MB/s/core measured) ⇒ a quiet 12-core box exceeds the 100 MB/s link → network-bound = linespeed | `ShardedParallelFoldEquivalenceTest` (serial≡sharded); opt-in real-chain ITs exercise the sharded path; commits `2f34feeb`/`b6604ad2`/`d25cd125`/`744c30b5`. NOTE: clean live line-rate demo is gated by environment — a 110 GB db re-scans on open (~10 min, [[#30]] persist-index), public-relay peer rate-limiting (3 vs 229 run-to-run), and co-tenant CPU contention |

Full `verify-rules` (license, commit-trailers, tech-debt, docs, native-access,
dependency-direction) is green across all of the above.

**Local data available (2026-06-17):** a **synced Preview cardano-node DB** (`db/preview/db/`
— ~14 GB immutable, chunks `00000`–`26487`, + `ledger/` snapshots + all genesis
configs) and a Conway devnet. Preview hard-forks Shelley→Alonzo **at epoch 0**, so its
chain begins at **Alonzo** (verified: chunk-0 block is `[5, alonzo]` with a 15-field
TPraos header) and runs Alonzo→Babbage→Conway — **no Byron/Shelley/Allegra/Mary blocks**.

**Next (the §10 table above lists what has since landed — overlay exact schedule,
Praos-header dispatch, KES/opcert authorship, genesis UTxO, `applyBlock`, and now the
era-agnostic `UtxoProjection` that replays the WHOLE Preview chain from genesis with
zero dangling inputs):**
- **Validated full replay (M8.10)** — the *tracking* replay is done (`UtxoProjection`
  over all chunks, no-dangling-input verified). What remains is a *validating* replay:
  per-tx witness/fee/script checks per era (a multi-era `LedgerValidator`; today's is
  Conway-only) + a UTxO-state cross-check against the Preview `ledger/` snapshot. This
  is the substantial multi-era validator effort.
- **Two-seed VRF stake lottery** — **DONE for the whole chain** (see below):
  `GenesisVrfReplay` reconstructs the epoch nonce from η₀ and verifies **every** block's
  VRF across Alonzo→Babbage→Conway (4,367,141 blocks). Remaining: the leadership
  *threshold* check (that the issuer's σ cleared the bar) — needs the per-epoch stake
  distribution ([`LeaderElection#isLeader`] exists; wiring the stake snapshot is the
  last sub-piece).

**VRF finding — SOLVED (2026-06-18).** The earlier "not offline-derivable" finding was
**wrong about the preimage**: η₀ is offline-derivable. The authoritative derivation
(ouroboros-consensus `Cardano.Tools.DBAnalyser.Block.Cardano`) is `η₀ = Nonce (hashWith
id content)` = **`Blake2b256` of the _exact raw shelley-genesis file bytes_** — not its
CBOR, and not a reformatted copy. The prior experiment hashed the *reformatted fixture*
(2742 B) instead of the on-disk config file (2692 B), so every combination missed.
With the exact bytes, `η₀ = 363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d`,
and **both** the nonce-VRF and leader-VRF of the real Preview slot-0 (and slot-20)
Alonzo headers `SodiumVrf`-verify against it via the confirmed `mkSeed`
(`seed = xor(Blake2b256(word64BE(slot) ‖ η₀), mkNonceFromNumber(0|1))`,
`mkNonceFromNumber n = Blake2b256(word64BE(n))`). Landed as `TPraosVrf` (+ `TPraosVrfTest`,
grounded on the exact genesis + real headers). The cryptographic PASS is definitive.

**Full-chain VRF from genesis — DONE (2026-06-18).** Extended the epoch-0 crack to the
**entire chain** via `GenesisVrfReplay`: reconstruct the epoch nonce from η₀ and verify
every block's VRF, era-aware. Two further reference-confirmed facts made it work end to
end (each pinned empirically against the real chain):
- **Nonce contribution differs by era:** TPraos folds `Blake2b256(nonceVrfOutput)`
  (`mkNonceFromOutputVRF`, single hash of the dedicated nonce VRF); Praos folds
  `Blake2b256(Blake2b256("N"‖vrfOutput))` (`vrfNonceValue`, the "N" double hash).
- **Candidate-freeze window is era-dependent:** **3k/f** for TPraos *and* Babbage
  (erratum 17.3 backwards-compat — ouroboros-consensus `partialConsensusConfigBabbage`),
  **4k/f** for Conway. Pinned exactly: a 3k/f-everywhere run verified all of Alonzo +
  *all* of Babbage (2,333,581 blocks) and failed at the very first **Conway** block
  (arm 7, epoch 647); the era-correct run verified **all 4,367,141 blocks** (13,012
  TPraos + 4,354,129 Praos), zero failures. (bean's production `HeaderMonitor` uses 4k/f
  — correct for Conway, the era it follows; *not* a bug.) `GenesisVrfReplay`
  (+ `GenesisVrfReplayTest`, `PreviewGenesisVrfIT`).

**Data is no longer the blocker (2026-06-18).** The full **preprod** Byron→Conway
immutable DB is downloadable via Mithril (`make snapshot-mithril-client NET=preprod`,
~3 GB compressed → ~19 GB; in-node-verifiable). With it on an external disk, the
pre-Alonzo **TPraos** eras' VRF (M8.6–M8.8 Shelley/Allegra/Mary) is now grounded — see
above. Remaining:
- **M8.5 Byron** — Byron is OBFT with a wholly different (non-segwit) block format;
  bean has no Byron block decoder yet. The genuinely large remaining piece.
- **Pre-Alonzo ledger** (Shelley/Allegra/Mary UTXOW) + **validated replay** — the
  multi-era `LedgerValidator` effort.
- **M8.11 mainnet** — same approach, a larger DB (mainnet Mithril ~150 GB).
