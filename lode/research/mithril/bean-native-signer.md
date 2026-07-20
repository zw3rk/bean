---
type: Research
title: "Bean-native Mithril signer — source-cited digest of the signer role"
---

# Bean-native Mithril signer — source-cited digest of the signer role

- **Status:** research (2026-07-20). Scopes what a Mithril **signer** does end-to-end,
  from primary sources, so bean can become a first-class Mithril participant **without
  a stock `mithril-signer` binary and without a cardano-node-format socket/db**.
- **Motivation:** on 2026-07-19 the ZW3RK **mainnet** producer moved from stock
  cardano-node to bean and thereby **lost Mithril signer participation**, because the
  stock `mithril-signer` needs (a) a cardano-node-format **immutable DB** to digest and
  (b) node **socket queries** (stake distribution, epoch, KES period, era datums) that
  bean does not serve. The owner rejected the run-the-signer-elsewhere workaround; the
  direction is: **bean itself signs**. This doc is the ground truth; the phased build is
  [../../plan/bean-native-mithril.md](../../plan/bean-native-mithril.md).
- **Companion docs (already in-tree):** [native-mithril-support.md](native-mithril-support.md)
  (2026-06-09 full client+signer survey — its "current baseline = external binary" framing is
  stale), [stm-verification.md](stm-verification.md) (the STM **verify**-side spec bean already
  implemented), [../../plan/mithril-in-node-verification.md](../../plan/mithril-in-node-verification.md)
  (Tier-1 ancillary Ed25519 + Tier-2 STM cert-chain verify — **done, proven live**).

## Provenance (rule 11 — cite the exact source)

All claims below are grounded in `input-output-hk/mithril` (default branch `main`),
**pinned at commit `e5f3c86bcdb9f6058c986071a80c41bcff6b884b`** (committed 2026-07-17), and
in the **live** `release-mainnet` aggregator (queried 2026-07-20). Release lineage: latest
tagged distribution **`2617.0`** (2026-04-23); the mainnet aggregator advertises
**`open_api_version 0.1.61`**. Every file path below is relative to that repo at that commit,
so a second-pass reviewer can `git show e5f3c86:<path>`.

Local file copies used for this digest live under the session scratchpad
(`…/scratchpad/mithril/*.rs`) — transient, not committed; the citations are the repo paths.

---

## 0. TL;DR — the two ground-truth answers the owner asked for

1. **What is a Mithril digest computed over — chunk FILES or per-block content?**
   **Per immutable FILE.** For the `CardanoDatabase` entity the signed message is a
   **Merkle-tree root over the per-immutable-file SHA-256 digests**: for each immutable file
   (`00001.chunk`, `00001.primary`, `00001.secondary`, `00002.chunk`, …) the digester computes
   `hex(SHA-256(file_bytes))`, orders them by `(file number, .chunk < .primary < .secondary)`,
   and builds a Merkle tree; the root is the message part `CardanoDatabaseMerkleRoot`. It never
   parses blocks. Source:
   `internal/cardano-node/mithril-cardano-node-internal-database/src/digesters/cardano_immutable_digester.rs`
   (`compute_merkle_tree` → `ComputedImmutablesDigests::compute_immutables_digests`,
   `entry.compute_raw_hash::<Sha256>()`) and its `signable_builder/cardano_database.rs`
   (`CardanoDatabaseSignableBuilder::compute_protocol_message`). **Consequence:** bean must be able
   to reproduce the **byte-exact cardano-node immutable chunk files** (or their SHA-256s) — this is
   the same MMR/root binding bean's client-side verify already reproduces live
   (`CardanoDatabaseDigests` / `MithrilMmr`, [../../plan/mithril-in-node-verification.md](../../plan/mithril-in-node-verification.md)),
   only now on the *produce* side.

2. **What key does Mithril registration use — the pool's KES, or a separate key?**
   **A separate, freshly-generated per-epoch Mithril BLS12-381 key pair**, *bound to the pool
   identity by a KES signature over it* + the pool's **operational certificate**. The signer:
   (i) generates a new BLS `Initializer` (`sk`, `vk`, proof-of-possession) each epoch
   (`mithril-stm/src/protocol/participant/initializer.rs::Initializer::new`); (ii) **KES-signs the
   192-byte `vk‖pop`** with the pool's KES hot key (`Sum6KesSig`), presenting the opcert
   (`mithril-common/src/crypto_helper/cardano/key_certification.rs::StmInitializerWrapper::setup` →
   `kes/signer_with_key.rs::KesSignerStandard::sign`). The **KES key never signs snapshots** — it
   only authenticates the Mithril key at registration. Snapshots are signed with the Mithril BLS
   `sk`. **Custody consequence:** the bean signer needs the **same KES hot key + opcert the block
   producer already holds** (once per epoch, to sign the new Mithril vkey), and its **own** Mithril
   BLS key store. This is precisely why the signer cannot trivially run elsewhere without shipping
   the KES hot key.

Everything else is orchestration bean can own in-JVM. The crypto bean needs is **already present**
(blst via FFM `Bls12381`; the STM concatenation verify math is ported in `MithrilBls`/`Lottery`/
`MithrilMerkle`) — the signer adds only BLS **keygen + individual-sign + PoP**, all over the same
primitive.

---

## 1. What a Mithril signer *is*

Mithril is a **stake-based threshold multi-signature (STM)** overlay on Cardano. Per epoch, a set
of SPO-run **signer** nodes each hold a share of stake; for each thing to certify (a "signed
entity"), each signer runs a **local lottery** whose win-probability is proportional to its stake,
and for each won lottery index produces a **BLS single signature** over a canonical message. An
**aggregator** collects single signatures and, once ≥ `k` distinct winning indices are gathered,
aggregates them into one **STM certificate** (a compact multi-signature + Merkle batch proof).
Clients verify the certificate against a genesis-rooted chain of aggregate verification keys —
which bean already does on the consume side.

The signer's job, therefore, is a small, well-bounded loop:
**register keys → learn what needs signing → run the lottery → emit single signatures → repeat each
epoch.** It never aggregates and never produces certificates (that is the aggregator's job).

Top-level source: `mithril-signer/src/runtime/{state_machine.rs, runner.rs}`,
`mithril-signer/src/services/{single_signer.rs, epoch_service.rs, signer_registration/, signature_publisher/}`.

---

## 2. The signer state machine + epoch cadence

`mithril-signer/src/runtime/state_machine.rs`. The signer is a **tick loop** (fixed `interval`,
`StateMachine::run` → `cycle`) over four states:

```
Init ──► Unregistered{epoch} ──► ReadyToSign{epoch}         (registered AND eligible to sign this epoch)
                              └─► RegisteredNotAbleToSign{epoch}  (registered but not eligible this epoch)
```

Per cycle it reads the **current time point** (epoch + chain point) from its node and:

- **`Init`** → read epoch, set era checker → `Unregistered`.
- **`Unregistered`** → fetch `epoch-settings` / signer registrations + the Mithril network config from
  the aggregator; if a new epoch, **update stake distribution**, **register** (§4), then check
  `can_sign_current_epoch()` → `ReadyToSign` or `RegisteredNotAbleToSign`
  (`transition_from_unregistered_to_one_of_registered_states`).
- **`ReadyToSign`** → each cycle, if the epoch is unchanged, ask `get_beacon_to_sign(timepoint)`; if a
  new **beacon to sign** exists (an open message the aggregator wants, not yet signed by us), build the
  protocol message, sign it, publish, and record the signed beacon (`cycle_ready_to_sign`).
- Any state → **epoch change** collapses back to `Unregistered` (re-register for the new epoch).

**Epoch offsets** (`mithril-common/src/entities/epoch.rs`) — load-bearing timing:

| Const | Value | Meaning |
|---|---|---|
| `SIGNER_RETRIEVAL_OFFSET` | `-1` | signing in epoch `e` uses the signer set retrieved at `e-1` |
| `SIGNER_RECORDING_OFFSET` | `1` | a registration in epoch `e` is *recorded* for `e+1` |
| `SIGNER_SIGNING_OFFSET` | `2` | a signer registering in epoch `e` can **sign starting at `e+2`** |
| `EPOCH_SETTINGS_RECORDING_OFFSET` | `2` | epoch settings recorded 2 epochs ahead |
| `CARDANO_STAKE_DISTRIBUTION_SNAPSHOT_OFFSET` | `2` | CSD snapshot offset |

So there is a **two-epoch warm-up**: bean must register in epoch `e` to sign in `e+2`, using the stake
distribution that stabilises for that future epoch. Registration is **idempotent per epoch** — one new
Mithril key per epoch, persisted (`mithril-signer/src/database/record/protocol_initializer_record.rs`
stores the per-epoch `ProtocolInitializer` as JSON keyed by epoch), reused across cycles within the epoch.

---

## 3. The STM crypto the signer actually runs (produce side)

The deployed scheme is **`concatenation`** (BLS + Merkle; the classic IACR 2021/916 fig. 6). The live
mainnet aggregator advertises `"aggregate_signature_type": "Concatenation"`. (The `halo2_snark` /
`ivc_halo2_snark` proof systems and the `future_snark`/Schnorr keys in the tree are **feature-gated,
not deployed** — ignore them; they appear only behind `#[cfg(feature = "future_snark")]`.)

BLS variant = blst **`min_sig`** (`mithril-stm/src/signature_scheme/bls_multi_signature/`):
**signature ∈ G1 (48 B compressed), verification key ∈ G2 (96 B compressed)**, message hashed to
**G1** with an **empty DST**, verify = pairing `e(H(msg), vk) == e(sig, g2_gen)`.

### 3.1 Key generation — `Initializer::new`

`mithril-stm/src/protocol/participant/initializer.rs`:
```
bls_signing_key = BlsSigningKey::generate(rng)              // 32 random IKM bytes → blst key_gen
vk_pop          = VerificationKeyProofOfPossessionForConcatenation::from(&sk)
```
`BlsSigningKey::generate` (`signature_scheme/bls_multi_signature/signing_key.rs`) fills 32 bytes of IKM
and calls **`blst::min_sig::SecretKey::key_gen(ikm, &[])`** (blst's HKDF-based keygen; the salt/expand
is blst-internal — bind it, do not re-derive by hand). `sk.to_bytes()` = 32-byte scalar.

### 3.2 Proof of possession — `BlsProofOfPossession::from(&sk)`

`signature_scheme/bls_multi_signature/proof_of_possession.rs`:
```
k1 = sk.sign(POP, &[], &[])          // a BLS min_sig signature (G1) of the fixed domain tag POP
k2 = g1_generator · sk               // scalar_to_pk_in_g1(sk)
pop = k1(48B) ‖ compress(k2)(48B)    // 96 bytes
```
The **verification key** is `vk = g2_generator · sk` (96 B G2). The registration object
`VerificationKeyProofOfPossessionForConcatenation.to_bytes()` = **`vk(96) ‖ pop(96)` = 192 bytes**.
(Open question OQ-3: confirm the exact `POP` constant bytes from `bls_multi_signature/mod.rs`.)

### 3.3 Individual (single) signature — `ConcatenationProofSigner::create_single_signature`

`mithril-stm/src/proof_system/concatenation/signer.rs`:
```
message_with_commitment = avk_merkle_commitment.concatenate_with_message(message)   // = message ‖ avk_root
sigma = signing_key.sign(message_with_commitment)                                   // BLS min_sig: sk · H_G1(m)
indices = for i in 0..m: is_lottery_won(phi_f, sigma.evaluate_dense_mapping(m, i), stake, total_stake)
if indices.is_empty() → LotteryLost   else  SingleSignature{ sigma, won_indexes: indices, signer_index }
```
- `concatenate_with_message(msg)` = **`msg ‖ avk_root`** (the AVK Merkle root appended). `msg` itself is
  the `ProtocolMessage.compute_hash()` bytes (SHA-256 hex; see §5).
- `evaluate_dense_mapping(m, i)` = **`Blake2b-512("map" ‖ msg ‖ le64(i) ‖ sigma)`** — a 64-byte lottery
  eval value. **bean already implements this exactly** (`MithrilBls.evaluateDenseMapping`).
- `is_lottery_won(phi_f, ev, stake, total_stake)`: win iff `ev/2^512 < 1 − (1−phi_f)^(stake/total_stake)`,
  computed by the **rational Taylor comparison** (not f64). **bean already implements this exactly**
  (`Lottery`, validated over 2000 seeded cases vs an independent impl).

**Delta vs what bean already has (verify side):** bean's `MithrilBls.verify`/`verifyAggregate` +
`Lottery` + `MithrilMerkle` (AVK root) are the *verify* directions of exactly these operations. The
signer adds **keygen (§3.1), PoP (§3.2), and `sign` = `sk · H_G1(msg‖avk_root)`** — the last is a single
`Bls12381.g1ScalarMul(Bls12381.g1HashToGroup(m, EMPTY_DST), skScalar)`. See the plan for the precise
(tiny) FFM surface.

### 3.4 Building the signer for the epoch — `try_create_signer` / `SignerBuilder`

To sign, the initializer is turned into a `Signer` bound to the **closed key registration** of the epoch
(`Initializer::try_create_signer(&ClosedKeyRegistration)`): it recomputes the AVK Merkle commitment over
**all** registered `(vk_pop, stake)` parties, finds its own `signer_index`, and captures `total_stake`.
On the signer node this is done by `mithril-common` `SignerBuilder::restore_signer_from_initializer`
using the **`current_signers_with_stake`** the aggregator published for the epoch
(`mithril-signer/src/services/single_signer.rs::build_protocol_single_signer`). So the signer needs the
epoch's **full registered signer set** (each party's `vk_pop` + stake) — which the aggregator serves —
to build the same AVK every other signer builds. bean's `MithrilMerkle` already builds this AVK on the
verify side.

---

## 4. Registration — the KES-bound identity proof

`mithril-common/src/crypto_helper/cardano/key_certification.rs`
(`StmInitializerWrapper::setup`, `KeyRegWrapper::register`) + the wire message
`mithril-common/src/messages/register_signer.rs` + adapter
`mithril-signer/src/message_adapters/to_register_signer_message.rs`.

**Signer side (produce the registration):**
1. `Initializer::new(params, stake, rng)` → fresh Mithril BLS key + `vk_pop` (§3.1–3.2).
2. **KES-sign** the identity: `kes_signature = kes_signer.sign(vk_pop.to_bytes() /*192B*/, current_kes_period)`.
   `KesSignerStandard::sign` (`kes/signer_with_key.rs`): read the KES secret key + opcert from files,
   compute `kes_evolutions = current_kes_period − opcert.start_kes_period`, **evolve an ephemeral copy of
   the KES key forward `kes_evolutions` times** (`kes_sk.update()`), then `kes_sk.sign(message)` →
   `Sum6KesSig` (448 B). Returns `(sig, opcert)`. **This is bean's exact KES machinery**
   (`crypto/Sum6Kes`, `crypto/OperationalCert`, forge KES evolution).
3. POST `/register-signer` (§6) with `RegisterSignerMessage`:
   `epoch`, `party_id` (pool bech32), `verification_key` = **hex(JSON `{"vk":[…96…],"pop":[…96…]}`)**,
   `verification_key_signature` = **hex(JSON of the `Sum6KesSig`)**, `operational_certificate` =
   **hex(JSON opcert array)**, `kes_period` (wire name; value = `kes_evolutions`).

**Registrar side (aggregator; how it validates — informs what bean must get right):**
`KeyRegWrapper::register` (a) verifies the **KES signature over `vk_pop.to_bytes()`** against the opcert
at `kes_evolutions` (`KesVerifierStandard`), (b) derives the **PoolID from the opcert**
(`opcert.compute_protocol_party_id()`), (c) requires that PoolID to **exist in the stake distribution**
with some stake, (d) registers `(stake, vk_pop)`. Non-certified registration (party-id only, no opcert)
is **decommissioned** — the code prints a "tests only" warning and is gated behind
`allow_skip_signer_certification`. So on mainnet the **opcert + KES signature are mandatory**, and the
signer's stake must be visible in the aggregator's stake distribution for the target epoch.

**Key custody summary (design-driving):**

| Material | Who holds it today (cardano-node + mithril-signer) | Where it must be for bean |
|---|---|---|
| Pool **KES hot key** (`Sum6Kes`) + **opcert** | producer holds KES; signer reads the *same* KES sk file + opcert | bean already holds these for forging — reuse, **once per epoch** at registration |
| **Mithril BLS `sk`** (per-epoch) | mithril-signer generates + persists to its SQLite | **new** bean-owned per-epoch key store |
| Cold key | offline | unchanged (opcert already issued) |

The Mithril BLS key is low-stakes (it certifies snapshots, not blocks; compromise ≤ the epoch, and the
aggregator caps damage by stake). The **KES key is the sensitive one**, and bean **already** custodies it
for block production — Mithril adds no new sensitive secret, only a new *use* of the KES key (one extra
signature per epoch over a 192-byte Mithril vkey).

---

## 5. What gets signed on mainnet today (the messages)

Live `release-mainnet` `/aggregator` capabilities (2026-07-20) — **five** signed entity types, all
`Concatenation`:

```
MithrilStakeDistribution, CardanoStakeDistribution, CardanoImmutableFilesFull,
CardanoDatabase, CardanoTransactions
```

`/epoch-settings` at epoch **644**: protocol params **k=1944, m=16948, phi_f=0.2**; **16** current
signers (the whole mainnet Mithril signer set is small — a strong argument for bean joining). Every
message that gets BLS-signed is a **`ProtocolMessage`** — an `EnumMap<part → value>` hashed by
`compute_hash` = `hex(SHA-256(Σ key.to_string() ‖ value))` in **enum-declaration order**. bean already
implements this exactly (`ProtocolMessage.computeHash`, verified == a real cert's `signed_message`).

The entity builders set the **entity-specific** part; a **seed builder** injects the **common** parts
(`next_aggregate_verification_key`, `next_protocol_parameters`, `current_epoch`) into every message
(`mithril-signer/src/services/signable_builder/signable_seed_builder.rs`). So every certificate carries
the next epoch's AVK — the chain-of-trust link bean's verifier already walks.

| Entity | Beacon | Entity part(s) | Message source |
|---|---|---|---|
| **`CardanoDatabase`** (v2, incremental) | `CardanoDbBeacon{epoch, immutable_file_number}` | `cardano_database_merkle_root` = MMR/Merkle root over per-immutable-file SHA-256 digests | `…internal-database/src/signable_builder/cardano_database.rs` |
| **`MithrilStakeDistribution`** | `Epoch` | *(empty entity part)* — the message is only the seed parts, i.e. certifies **next epoch's AVK** | `mithril-common/src/signable_builder/mithril_stake_distribution.rs` |
| **`CardanoStakeDistribution`** | `Epoch` | `cardano_stake_distribution_epoch` + `cardano_stake_distribution_merkle_root` (Merkle over per-pool stake) | `mithril-common/src/signable_builder/cardano_stake_distribution.rs` |
| **`CardanoTransactions`** | `BlockNumber` | `cardano_transactions_merkle_root` + `latest_block_number` (Merkle over tx set) | `mithril-common/src/signable_builder/cardano_transactions.rs` |
| **`CardanoImmutableFilesFull`** | `CardanoDbBeacon` | legacy full-snapshot digest — superseded by `CardanoDatabase`; still advertised (OQ-2) | (legacy; no current signable builder in-tree besides `cardano_database`) |

**bean's initial target = `CardanoDatabase` + `MithrilStakeDistribution`.** They are the ones the
node-bootstrap trust rests on, the two bean's client already verifies, and the two whose inputs bean
already has (immutable files + σ). `CardanoTransactions` / `CardanoStakeDistribution` need a tx-Merkle
index / per-pool stake Merkle and can be later phases. `CardanoImmutableFilesFull` is legacy.

**`CardanoDatabase` message construction (byte-exact):**
`CardanoDatabaseSignableBuilder::compute_protocol_message(beacon)` = `compute_merkle_tree(dirpath,
beacon).compute_root().to_hex()` set as `CardanoDatabaseMerkleRoot`. The tree
(`compute_merkle_tree`, §0.1): leaves = `hex(SHA-256(file))` for every immutable file `≤
beacon.immutable_file_number`, ordered by `ImmutableFile` order (number, then `.chunk/.primary/.secondary`),
node combine = the `MKTree` hash. **bean already reproduces this exact root live**
(`CardanoDatabaseDigests` + `MithrilMmr`, Blake2s node-combine, live-recomputed 79,749-entry preview root
`1c06470d…` at beacon 26582 — [../../plan/mithril-in-node-verification.md](../../plan/mithril-in-node-verification.md)).
The signer path is the *same computation over bean's own immutable data*.

---

## 6. The aggregator protocol the signer speaks

Base: `https://aggregator.<network>.api.mithril.network/aggregator` (mainnet:
`release-mainnet`; `networks.json` pins per-network aggregator URL + genesis/ancillary/era vkeys).
Signer-facing endpoints (HTTP JSON), from the runner + `mithril-aggregator-client`:

| Method + path | Signer use |
|---|---|
| `GET /epoch-settings` | current/next signers, `signer_registration_protocol_parameters` (k,m,phi_f), epoch |
| `GET /` | capabilities: which `signed_entity_types` are active, `aggregate_signature_type` |
| `POST /register-signer` | register the epoch's Mithril key (§4 `RegisterSignerMessage`) |
| `GET` (network config / protocol config) | `MithrilNetworkConfiguration` for the epoch (era, params) |
| **beacon-to-sign / pending** | what to sign now (open messages) — driver for `get_beacon_to_sign` |
| `POST /register-signatures` | submit single signatures (§7 `RegisterSignatureMessageHttp`) |

Registration and signature messages are the two the bean signer must **produce**; the rest are reads bean
already knows how to do (bean has `MithrilAggregatorClient` for the download/verify side — the signer adds
the POSTs). Exact request/response schemas are in the repo `openapi.yaml` (advertised
`open_api_version 0.1.61`); pin field names from `mithril-common/src/messages/*.rs` (they carry the golden
JSON vectors, e.g. `register_signer.rs`, `register_signature.rs`).

### 6.1 Signature diffusion is moving to DMQ (note for the plan)

There are now **two** signature-publish paths (`mithril-signer/src/services/signature_publisher/`):
- **HTTP** (`http.rs`) — `POST /register-signatures` with `RegisterSignatureMessageHttp` (JSON).
- **DMQ** (`dmq.rs`) — `RegisterSignatureMessageDmq`, a **binary** message published over Cardano's
  **Decentralized Message Queue** (`mithril_dmq::DmqPublisherClient`; `networks.json` pins a
  `dmq-minimum-version`). Layout: `u16 len ‖ signed_entity_type_bytes ‖ u32 len ‖ protocol_single_sig_bytes`.

A `delayer`/`retrier` can run both. **HTTP remains available and is the simplest first target for bean;**
DMQ is the strategic direction (removes the aggregator as a submission bottleneck) and is a later phase.

---

## 7. Exactly what the signer consumes from its Cardano node

This is the crux of the owner's problem. The stock signer talks to its node in **two** ways:

### 7.1 Socket/CLI queries — the `ChainObserver` interface

`internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/interface.rs` — the whole surface:

```rust
trait ChainObserver {
    async fn get_current_datums(&self, address) -> Vec<TxDatum>;   // era-reader markers (on-chain)
    async fn get_current_era(&self) -> Option<String>;
    async fn get_current_epoch(&self) -> Option<Epoch>;
    async fn get_current_chain_point(&self) -> Option<ChainPoint>; // slot, hash, block number
    async fn get_current_stake_distribution(&self) -> Option<StakeDistribution>; // PoolId → Stake
    async fn get_current_kes_period(&self) -> Option<KesPeriod>;   // from tip slot / slotsPerKESPeriod
}
```

Two implementations exist: `cli_observer.rs` (shells out to `cardano-cli query …`) and
`pallas_observer.rs` (speaks **N2C LocalStateQuery** directly via pallas). Both hit the node for:

- **`get_current_stake_distribution` → `StakeDistribution` = map `PoolId → Stake`.** This is the
  **"set" stake snapshot** (the stabilised stake distribution for the epoch). **bean already computes
  this internally** for leader election (`consensus/LeaderElection`, `ledger-conway/StakeSnapshots`,
  `PoolDistributionSource`, per-pool σ). bean can serve it from its own ledger — **no external node,
  no LSQ round-trip**.
- **`get_current_epoch` / `get_current_chain_point` / `get_current_era`** — bean has all of these
  (SlotClock, chain tip, era).
- **`get_current_kes_period`** — `tip_slot / slotsPerKESPeriod`; bean has the genesis params + tip.
- **`get_current_datums(address)`** — reads the **Mithril era marker** datums from a fixed Cardano
  address (`era-reader adapter-type: cardano-chain`; `era.addr`/`era.vkey` in `networks.json`). bean
  follows the chain and can read a UTxO's datum at an address. This gates which Mithril **era**
  (`SupportedEra`, e.g. `Pythagoras`) is active — needed to stay wire-compatible.

### 7.2 The immutable DB it digests

For `CardanoDatabase`/`CardanoImmutableFilesFull` the signer digests a **cardano-node-format immutable
DB directory** — the `NNNNN.chunk/.primary/.secondary` trios — via
`ImmutableDigester::compute_merkle_tree` (§0.1). The stock signer assumes the cardano-node it runs beside
maintains this directory. **bean's `ImmutableDb` stores settled blocks in its own format**, not the
cardano-node chunk layout — this is gap (a) the owner hit.

Two ways to close gap (a): **(i)** bean **emits** cardano-node-format immutable chunk files (so even a
stock signer binary could digest them), or **(ii)** bean **computes the digests natively** from its own
store — the same per-file SHA-256 → Merkle root bean's client verify already reproduces. Trade-offs are
in the plan; the ground truth here is only that the digest is **over the chunk files' bytes**, so either
path must produce **byte-identical chunk file contents** (or their SHA-256s). See OQ-1: is bean's raw
block-bytes concatenation into `.chunk` byte-identical to cardano-node's `ImmutableDB` chunk framing (and
do `.primary`/`.secondary` index files' bytes enter the digest — **yes**, all three files per trio are
hashed, so their exact bytes matter)?

### 7.3 Nothing else

The signer does **not** need a validating node beyond the above: it does not query UTxO, does not need
LocalTxSubmission, does not forge. It needs epoch/era/tip/**stake distribution**/KES period/era-datums +
the immutable files' digests. bean has (or trivially derives) all of it internally.

---

## 8. Why this is highly tractable for bean (reuse inventory)

| Signer need | Bean already has | Gap |
|---|---|---|
| BLS12-381 min_sig primitive | `Bls12381` (blst via FFM): g1/g2 add, scalar-mul, MSM, `g1HashToGroup`, `g2Generator`, millerLoop, finalVerify | **`blst_keygen`** (ikm→scalar) + a G1 generator const for `k2 = g1·sk` |
| STM single-sig **verify** + dense-mapping eval | `MithrilBls.verify`/`evaluateDenseMapping`/`verifyAggregate` | promote to **sign**: `sk·H_G1(m‖avk_root)` (reuses existing ops) + PoP |
| Lottery `is_lottery_won` (rational Taylor) | `Lottery` (validated 2000 cases) | none |
| AVK Merkle commitment/root | `MithrilMerkle` (batch-path verify), `MithrilMmr`, `CardanoDatabaseDigests` | build-tree from own signer set (have the pieces) |
| `ProtocolMessage.compute_hash` | `ProtocolMessage` (== real cert `signed_message`) | set the produce-side parts |
| KES `Sum6Kes` sign + evolve + opcert | `crypto/Sum6Kes`, `OperationalCert`, forge KES evolution | sign the 192-byte vkPoP once/epoch |
| Stake distribution `PoolId→Stake` | `StakeSnapshots`/`PoolDistributionSource`/`LeaderElection` σ | expose as the signer's stake source |
| Aggregator HTTP client | `MithrilAggregatorClient` (download/verify) | add `POST /register-signer`, `/register-signatures` |
| Immutable-file SHA-256 → Merkle root | `CardanoDatabaseDigests` + `MithrilMmr` (live-reproduced a real root) | drive it from own store / emit chunk files |

The one genuinely new primitive is **`blst_keygen`** — a single blst downcall, exactly the pattern of the
existing `ed25519-dalek verify_batch` cdylib and the `Bls12381` FFM leaf. **No Rust `mithril-stm` binding
is required** (contra the 2026-06-09 doc's Option B): bean's ported STM math + blst already cover the
signer.

---

## 9. Open questions for the second pass (rule 11)

- **OQ-1 (digest byte-exactness):** Is bean able to reproduce **byte-identical** cardano-node
  `ImmutableDB` chunk files (`.chunk` block framing) **and** the `.primary`/`.secondary` secondary-index
  files — all three of which are SHA-256'd? Verify against `ImmutableFile::compute_raw_hash` and the
  ouroboros-consensus `ImmutableDB` chunk/index on-disk format. (bean's client verify only needed the
  *root* from a fetched digests list; producing requires the *files*.) This is the single biggest
  correctness risk and decides Option (i) vs (ii) in the plan.
- **OQ-2 (`CardanoImmutableFilesFull`):** Confirm whether mainnet still *actively signs* it or only
  advertises it for legacy clients, and its exact message (cumulative digest vs superseded). If it is
  dormant, bean can skip it entirely and target `CardanoDatabase`.
- **OQ-3 (PoP constant):** Confirm the exact `POP` domain-tag bytes and the `sign(POP, &[], &[])` DST/aug
  used for `k1` (`bls_multi_signature/mod.rs`), plus that `k2` compression matches `Bls12381.g1Compress`.
- **OQ-4 (serialization byte-exactness):** Pin the exact wire encodings the bean signer must **produce**:
  (a) `VkPoP` on the wire = hex(JSON `{"vk":[...],"pop":[...]}`) but KES-signed over the 192-byte binary
  `to_bytes()` — confirm both; (b) `SingleSignature` JSON `{"sigma":[…48…],"indexes":[…],"signer_index":N}`;
  (c) the `Sum6KesSig` JSON shape and opcert JSON array shape (goldens in `register_signer.rs`).
- **OQ-5 (era reader):** Which `SupportedEra` is active on mainnet now, and does bean need the era-marker
  datum read to register correctly, or is the default era safe for `CardanoDatabase`? Confirm from a live
  `era.addr` datum + `EraChecker` usage.
- **OQ-6 (beacon-to-sign):** The exact endpoint/flow `get_beacon_to_sign` uses to learn the open message
  (pull vs the aggregator's advertised pending) and how `immutable_file_number` for the beacon is chosen
  (aggregator-advertised vs signer-observed). Pin from `mithril-signer/src/runtime/runner.rs` +
  `services/certifier.rs`.
- **OQ-7 (DMQ):** Whether mainnet will require DMQ (vs HTTP) for signature submission within a horizon
  that matters, and the DMQ transport bean would need (`mithril_dmq` speaks a Cardano mini-protocol —
  cost to implement natively vs staying HTTP).
- **OQ-8 (stake distribution equivalence):** Prove bean's internal σ **equals** cardano-cli
  `query stake-distribution` / the pallas observer output **value-for-value** for a given epoch
  (mark/set/go semantics; the `SIGNER_RETRIEVAL_OFFSET = -1`). A mismatch → the aggregator rejects
  registration (PoolID/stake check) or the AVK diverges (wrong `total_stake`).

## 10. Primary sources (pin these)

- Repo `input-output-hk/mithril` @ `e5f3c86bcdb9f6058c986071a80c41bcff6b884b` (2026-07-17); dist `2617.0`;
  mainnet `open_api_version 0.1.61`.
- Digest: `internal/cardano-node/mithril-cardano-node-internal-database/src/digesters/{immutable_digester.rs,cardano_immutable_digester.rs}`;
  `…/signable_builder/cardano_database.rs`.
- Registration + KES binding: `mithril-common/src/crypto_helper/cardano/{key_certification.rs,opcert.rs,kes/signer_with_key.rs}`;
  `mithril-signer/src/message_adapters/to_register_signer_message.rs`; `mithril-common/src/messages/register_signer.rs`.
- STM produce math: `mithril-stm/src/protocol/participant/{initializer.rs,signer.rs}`,
  `mithril-stm/src/proof_system/concatenation/{signer.rs,eligibility.rs,single_signature.rs}`,
  `mithril-stm/src/signature_scheme/bls_multi_signature/{signing_key.rs,proof_of_possession.rs,signature.rs}`.
- Signer runtime + node consumption: `mithril-signer/src/runtime/{state_machine.rs,runner.rs}`,
  `mithril-signer/src/services/{single_signer.rs,epoch_service.rs,signature_publisher/{http.rs,dmq.rs}}`,
  `internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/{interface.rs,cli_observer.rs,pallas_observer.rs}`.
- Cadence: `mithril-common/src/entities/epoch.rs`. Network config: `networks.json`.
- Live: `GET https://aggregator.release-mainnet.api.mithril.network/aggregator` + `/epoch-settings` (2026-07-20).
- Paper: IACR 2021/916 (concatenation scheme, fig. 6). Docs: https://mithril.network/doc.
