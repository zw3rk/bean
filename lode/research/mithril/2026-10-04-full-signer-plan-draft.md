# MITHRIL-PLAN-DRAFT — full Mithril signer support for bean (research + draft plan)

Date: 2026-10-04. Status: DRAFT for owner review. Research and planning only: no code was changed in
the bean repository.

## 0. Result in brief

- **Pinned upstream release: Mithril `2630.1-hotfix`, commit `3f6cb73f491eb3195d02318643e40836fb093acc`**
  (aggregator 0.9.22, signer 1.1.9, mithril-common 0.7.14, `openapi.yaml` 0.1.68). The public mainnet
  aggregator reports `"aggregator_node_version":"0.9.22+3f6cb73"` (`data/mithril/mainnet-status.json`),
  so this is the exact release that serves api 0.1.68 on mainnet. `release-preprod` runs the same build
  (`data/mithril/release-preprod-status.json`).
- **Three formulas are now proven byte-exact against real mainnet data** with read-only scripts
  (§1.3):
  - CardanoStakeDistribution root for epoch 658 (2,673 pools).
  - CardanoDatabase root for beacon (659, 9233) (27,702 file digests).
  - One complete CardanoTransactions block range [14022495, 14022510) (55 tx hashes). This range
    links to a real mainnet certificate root through the aggregator's own proof.
  - The `signed_message` hash scheme also holds on 22/22 real certificates.
- **CardanoStakeDistribution (CSD) is cheap.** Bean already holds the input, the `mark` stake snapshot
  (`B:node-app/.../localclient/SnapshotNodeQueryState.java:478-489`). The tree helper already exists
  (`MithrilMmr`). Missing: the leaf encoding (bech32 pool id ‖ decimal stake), the `epoch-1` beacon,
  and wire JSON.
- **CardanoTransactions (CTx) needs whole-chain history.** The signed root is a Merkle map over *every*
  non-empty 15-block range from block 0. Mainnet has 927,755 such ranges at block 14,022,629 (proof
  MMR size, §1.3), and 124,286,726 transactions overall (Koios, §5.4).
  - Bean does not need to keep tx hashes. It needs one persistent root per range (≈37 MB on mainnet),
    plus a computed tail over its volatile chain.
  - A snapshot-booted node must backfill the pre-snapshot history once.
- **CardanoDatabase (CDB) needs one SHA-256 digest per immutable file from file 0.** That is 27,702
  digests, ≈0.9 MB. It does not need to keep the 232.8 GB of bytes.
  - On a snapshot-booted node, the best option is a one-pass streaming backfill from Mithril's own
    CDB immutable archives. The archives are verified (certified digests plus hash-chain linkage to
    bean's own chain).
  - The same pass also feeds the CTx backfill.
- **New failure mode.** A signature over a wrong message is *accepted for authentication*, then
  rejected with **HTTP 500** (`U:mithril-aggregator/src/http_server/routes/signatures_routes.rs:134-136`).
  Or it is buffered with 202 and silently dropped. Bean today retries 5xx every tick
  (`B:MithrilSignerLoop.java:735-761`). So a miscomputed message gives no clean negative signal.
  Shadow-mode comparison against sealed certificates is mandatory (§6, §7.6).

Citation prefixes:
- `U:` = mithril @ `3f6cb73f` (clone: `$G/../mithril-upstream`).
- `P:` = pallas @ `v1.3.0` = `bbcdb7108a25f0d79f6814fc9cc5d8796468f131`. This is the version the
  mithril `Cargo.lock` pins (clone: `$G/../pallas-upstream`).
- `B:` = bean @ `fb6b665f1` (`node-app/src/main/java/com/zw3rk/bean/node/...` abbreviated `.../`).
- `data/` = `$G/data/mithril/`. All API responses were fetched read-only on 2026-10-04 between
  00:36 and 00:48 UTC.

---

## 1. Provenance and verification already done

### 1.1 Upstream pin

| Tag | Commit | openapi | aggregator | signer |
|---|---|---|---|---|
| `unstable` | `bdeaceb8` | 0.1.71 | 0.10.16 | 1.2.4 |
| **`2630.1-hotfix`** | **`3f6cb73f`** | **0.1.68** | **0.9.22** | **1.1.9** |
| `2630.0` | `23e124d9` | 0.1.68 | 0.9.18 | 1.1.6 |
| `2617.0` | `2478748e` | 0.1.61 | 0.8.47 | 1.0.0 |

Source: `git show <tag>:openapi.yaml`, `git show <tag>:mithril-*/Cargo.toml`. Mainnet, preprod and
pre-release-preview all report `0.9.22+3f6cb73` (`data/*-status.json`). `testing-preview` already runs
0.10.16 / api 0.1.71 (`data/testing-preview-status.json`). That is the next release; it is not
analysed here.

### 1.2 Saved API responses (`data/`)

- Mainnet:
  - `mainnet-root.json` (api 0.1.68; 4 signed entity types).
  - `mainnet-status.json`, `mainnet-epoch-settings.json` (epoch 659), `mainnet-certificates.json`
    (latest 20).
  - `mainnet-protocol-configuration_{658,659,660}.json`. `_661` is empty: not yet available.
  - `mainnet-artifact_*.json` (lists).
  - `mainnet-csd-658.json` + `mainnet-cert-csd-658.json`.
  - `mainnet-cdb-9233.json` + `mainnet-cert-cdb-9233.json` + `mainnet-cdb-digests-latest.json`.
  - `mainnet-ctx-14022599.json`.
  - `mainnet-proof-ctx-b3a45929….json` (+ hex-decoded `proof-decoded.json`) +
    `mainnet-cert-ctx-proofanchor.json`.
  - `mainnet-signers_registered_659.json`.
  - `mainnet-cdn-immutable-sizes.txt` (HEAD Content-Length of 7 CDN archives).
- Testnets: `release-preprod-*`, `pre-release-preview-*`, `testing-preview-*` (root, status,
  protocol-configuration).
- Koios (public, read-only): `koios-blocks-14022495-14022509.json`,
  `koios-block-txs-14022495-14022509.json`, `koios-epoch-info-txcount.json`.

### 1.3 Byte-exact cross-checks (scripts in `data/scripts/`, outputs saved)

| Check | Script | Output | Result |
|---|---|---|---|
| MKTree golden `golden-1..5` → `3bbced15…` (`U:internal/mithril-merkle-tree/src/merkle_tree.rs:457-466`) | `mmr_check.py` | `mmr_check.out` | **True** |
| CSD(658) root over `mainnet-csd-658.json` (2,673 leaves `"{pool_bech32}{stake}"`, sorted) == cert `cardano_stake_distribution_merkle_root` `64cf7a69…` | `mmr_check.py` | `mmr_check.out` | **True** |
| CDB(659, 9233) root over the 27,702 published digests (ASCII hex leaves) == artifact `merkle_root` `3a6aa012…` | `mmr_check.py` | `mmr_check.out` | **True** |
| `signed_message` = SHA-256(Σ key‖value, enum order) for 20 recent certs + CSD-658 + CDB-9233 | `msg_check.py` | `msg_check.out` | **22/22** |
| CTx range [14022495,14022510): MKTree over the 55 Koios tx hashes (ASCII hex, ordered `(block_number, tx_hash)`) == published sub-proof root; `Blake2s256("14022495-14022510" ‖ sub_root)` == published master leaf; master root == cert root `f0bacd75…` | `ctx_range_check.py` | `ctx_range_check.out` | **True / True / True** |
| Master MMR size 1,855,502 ⇒ **927,755** non-empty block ranges up to block 14,022,629 | `ctx_range_check.py` | `ctx_range_check.out` | derived |

The MMR model checked here (raw leaves, `Blake2s256(l‖r)` merge, right-to-left peak bagging) is the
model bean's `B:.../mithril/MithrilMmr.java` already implements.

---

## 2. Signer mechanics common to all entity types (upstream @ 3f6cb73f)

1. **The signer never polls for an open message.** Each cycle (`run_interval` default 5,000 ms,
   `U:mithril-signer/src/configuration.rs:180`) the signer builds a local `TimePoint`. Sources:
   - epoch: chain observer;
   - `immutable_file_number`: the last *completed* immutable file;
   - `chain_point`: the volatile tip, with block number from `GetChainBlockNo`.

   Cites: `U:internal/mithril-ticker/src/ticker_service.rs:68-98`;
   `U:internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/pallas_observer.rs:314-334`.

   The signer maps the `TimePoint` to one beacon per allowed type
   (`U:mithril-common/src/entities/signed_entity_config.rs:51-99`). It drops locked or already-signed
   types and signs the **first** remaining one in enum order (`U:mithril-signer/src/services/certifier.rs:85-122`).
   The order is `MithrilStakeDistribution < CardanoStakeDistribution < CardanoDatabase <
   CardanoTransactions` (`U:mithril-common/src/entities/signed_entity_type.rs:62-77`).
2. **Compute, sign, publish, mark signed.** Cites:
   `U:mithril-signer/src/runtime/state_machine.rs:282-319,428-475`; `certifier.rs:124-148`. The
   message = the entity parts + the seed parts (`next_aggregate_verification_key`,
   `next_protocol_parameters`, `current_epoch`) (`U:mithril-common/src/signable_builder/signable_builder_service.rs:107-207`).
3. **Allowed types and CTx config come from `GET /protocol-configuration/{E-1}`** (the "aggregation"
   epoch), where E is the signer's current epoch (`U:internal/mithril-protocol-config/src/http.rs:63-100`;
   `U:mithril-signer/src/services/epoch_service.rs:217-244`). Mainnet 658/659/660 all carry
   `cardano_transactions_signing_config {security_parameter:100, step:30}` (`data/mainnet-protocol-configuration_*.json`).
4. **Aggregator side.**
   - The aggregator keeps at most one current open message per type. It opens a new one only when
     none exists for the exact beacon (`U:mithril-aggregator/src/runtime/runner.rs:207-237`).
   - A signature is first *authenticated* against the signer's own `signed_message`, with the current
     or the next stake distribution (`U:mithril-aggregator/src/tools/single_signature_authenticator.rs:26-71`).
     It is then verified against the **open message's** protocol message (`U:mithril-aggregator/src/services/certifier/certifier_service.rs:110-181`).
   - HTTP outcomes (`U:mithril-aggregator/src/http_server/routes/signatures_routes.rs:106-151`):

     | Outcome | HTTP |
     |---|---|
     | Registered | 201 |
     | Buffered (no open message yet) | 202 |
     | Already certified / expired | 410 |
     | Unauthenticated | 400 |
     | **Invalid against the open message** | **500** |

   - Buffered signatures are retried when the next open message of that type is created. Invalid ones
     are silently skipped (`U:mithril-aggregator/src/services/certifier/buffered_certifier.rs:43-82,91-119`).
5. **Open-message timeouts** (`U:mithril-common/src/entities/signed_entity_type.rs:145-154`):

   | Type | Timeout |
   |---|---|
   | MSD | 3,600 s |
   | CSD | 1,800 s |
   | CTx | 600 s |
   | CDB | 600 s |

6. **Wire.** Body of `POST /register-signatures` (`U:mithril-common/src/messages/register_signature.rs:14-35`):
   `{"entity_type": <SignedEntityType>, "party_id", "signature", "indexes", "signed_message"}`.
   `SignedEntityType` uses serde's default external tagging. Real shapes, all from `data/mainnet-certificates.json`
   and `data/mainnet-cert-*.json`:
   - `{"CardanoStakeDistribution":658}`
   - `{"CardanoTransactions":[659,14022599]}`
   - `{"CardanoDatabase":{"epoch":659,"immutable_file_number":9233}}`

   Golden CDB body: `U:mithril-common/src/messages/register_signature.rs:168-179`.
7. **Eligibility and registration are entity-independent.** It is the same per-epoch registered key,
   signer set and lottery bean already runs for MSD (`B:.../mithril/MithrilSignerLoop.java:565-619`).
   Adding entities adds no new registration rules.

---

## 3. Per-entity specification and bean mapping

### 3.1 CardanoStakeDistribution (CSD)

**Upstream (exact).**
- **Beacon.** `CardanoStakeDistribution(time_point.epoch − 1)` (`U:mithril-common/src/entities/signed_entity_config.rs:61-63`).
  It is signed *during* epoch `e+1` (`U:mithril-common/src/entities/signed_entity_type.rs:100`). So at
  current epoch C the signer signs CSD(C−1) with epoch C's key and AVK.
- **Message parts.** `cardano_stake_distribution_epoch = e` and `cardano_stake_distribution_merkle_root`,
  plus the seed parts (`U:mithril-common/src/signable_builder/cardano_stake_distribution.rs:64-88`).
- **Tree.** `MKTree` (MMR, raw leaves, Blake2s256 merge).
  - Leaf = UTF-8 of `format!("{pool_id}{stake}")` (`…/cardano_stake_distribution.rs:24-36`).
  - Order = `BTreeMap<PartyId,Stake>` key order (`U:mithril-common/src/entities/type_alias.rs:16`),
    which is byte order of the bech32 `pool1…` string.
- **Which stake snapshot.** The builder reads the store at `e + CARDANO_STAKE_DISTRIBUTION_SNAPSHOT_OFFSET(2)`
  (`U:mithril-common/src/entities/epoch.rs:42-44,94-97`). The signer writes its store at
  `current_epoch + 1` with the chain observer's "current stake distribution"
  (`U:mithril-signer/src/runtime/runner.rs:250-272`).
  - Composed: CSD(e) = the distribution the signer observed during epoch e+1.
  - That distribution = `GetStakeSnapshots` → `snapshot_mark_pool` per pool, **only pools with
    mark > 0**, keyed by bech32 pool id (`U:…/chain_observer/pallas_observer.rs:214-235`).
  - So CSD(e) = the `mark` snapshot taken at the e→e+1 boundary (comment `U:…/epoch.rs:42-43`).
- **Timing.** The CSD(658) certificate was initiated 2026-10-01T21:52:53Z and sealed 21:53:53Z, about
  8 minutes into epoch 659 (`data/mainnet-cert-csd-658.json`). There is one per epoch
  (`data/mainnet-artifact_cardano-stake-distributions.json`). The open message lasts 1,800 s.
- **Verified:** the formula reproduces the real CSD(658) root (§1.3).

**Bean today.**
- Exists:
  - MMR (`B:.../mithril/MithrilMmr.java`).
  - `ProtocolMessage` with both CSD part keys (`B:node-diagnostics/.../mithril/ProtocolMessage.java:48-61`).
  - Bech32 pool ids (`B:.../mithril/PoolIdBech32.java`).
  - The `mark` snapshot (`B:.../localclient/SnapshotNodeQueryState.java:478-489`, used to answer
    `GetStakeSnapshots`).
- Missing:
  - `cardanoStakeDistributionMessage(e, root, seed)`.
  - `entityTypeCardanoStakeDistributionJson(e)` and the body builder in `MithrilSignerWire`.
  - A `markSnapshot(epoch)` accessor on the signer seam (today `BeanMithrilChainObserver.stakeDistribution`
    answers set/mark for *leadership* epochs, `B:.../mithril/BeanMithrilChainObserver.java:30-46`).
  - A loop arm.
- Data not kept today: none.

**Unverified (must check before signing):**
- That bean's `mark().stakeByPool()` at epoch 659 equals `data/mainnet-csd-658.json` value for value,
  including the `mark > 0` filter and the pool set (2,673). This is an offline test against saved data.
- That bean's mark snapshot is already rotated when the loop first runs in epoch C. There is a race at
  the boundary. The guard: compute only after bean's ledger reports `currentEpoch() == C` and has
  folded the boundary.

### 3.2 CardanoTransactions (CTx)

**Upstream (exact).**
- **Beacon.** `CardanoTransactions(time_point.epoch, bn)`
  (`U:mithril-common/src/entities/signed_entity_config.rs:64-77`).
  - `bn = ⌊(tip_block_number − security_parameter) / step'⌋ · step' − 1`.
  - `step' = max(⌊step/15⌋·15, 15)` (`…/signed_entity_config.rs:132-157,189-197`).
  - `BlockRange::LENGTH = 15` (`U:mithril-common/src/entities/block_range.rs:28`).
  - Mainnet {100, 30}: beacons end in …99 / …69 and move every 30 blocks. Observed: 14022599,
    14022569, … (`data/mainnet-certificates.json`).
  - `tip_block_number` is the **volatile** tip (`GetChainBlockNo`, `U:…/pallas_observer.rs:314-334`).
- **Message parts.** `cardano_transactions_merkle_root`, `latest_block_number = bn`, plus the seed
  parts (`U:mithril-common/src/signable_builder/cardano_transactions.rs:69-92`).
- **Root = Merkle map over all non-empty block ranges with `start < bn`.**
  - Query: `U:internal/mithril-persistence/src/database/query/block_range_root_legacy/get_block_range_root.rs:20-27,51`.
  - Ranges come from block 0 (`U:internal/cardano-node/mithril-cardano-node-chain/src/chain_importer/block_ranges_importer.rs:100-157`).
    A range with no transactions is skipped (`:127-129`).
- **Per-range root.** `MKTree` over that range's tx hashes.
  - Leaf = UTF-8 of the lowercase-hex tx hash (`U:mithril-common/src/entities/cardano_transaction.rs:48-52`).
  - Order = `block_number, transaction_hash` (`U:…/query/cardano_transaction/get_cardano_transaction.rs:47-58,81`).
- **Map root.** `MKMap::new_from_iter` sorts by `BlockRange` (start, end). Each entry appends one leaf
  `Blake2s256(key ‖ value_root)` to an MMR (`U:internal/mithril-merkle-tree/src/merkle_map.rs:50-65,94-106,186-188`).
  - Key bytes = ASCII `"{start}-{end}"` (`U:…/block_range.rs:137-146`).
  - Merge = `Blake2s256(l‖r)` (`U:…/merkle_tree.rs:107-127`).
  - Leaves are pushed raw (`:358-372`).
- **Tx hash set.**
  - Every tx in every block, Byron included; EBBs have none.
  - Includes **phase-2-invalid** (`is_valid=false`) txs: pallas `txs()` iterates all bodies and only
    sets `success=false` (`P:pallas-traverse/src/block.rs:126-146`, `P:pallas-traverse/src/support.rs:5-43`).
  - Hash = Blake2b-256 of the original body bytes, or of the Byron tx (`P:pallas-traverse/src/tx.rs:106-113`).
  - Taken from `ScannedBlock::convert` (`U:…/mithril-cardano-node-chain/src/entities/scanned_block.rs:38-50`).
- **Import.**
  - From origin when nothing is stored (`U:…/chain_importer/blocks_and_transactions_importer.rs:62-75`;
    `…/chain_scanner/chain_reader_block_streamer.rs:112`), over N2C chain-sync.
  - Pipeline: import → legacy roots (`U:…/chain_importer/service.rs:49-66`).
  - Production defaults prune transactions older than 2,160 blocks below the highest range but **keep
    range roots** (`U:mithril-signer/src/configuration.rs:302-313`;
    `U:…/chain_importer/importer_with_pruner.rs:50-62`; `U:internal/mithril-persistence/src/database/repository/cardano_transaction_repository.rs:389-400`).
  - A preloader imports up to `tip − preload_security_parameter` at start. It locks CTx while running
    (`U:internal/signed-entity/mithril-signed-entity-preloader/src/cardano_transactions_preloader.rs:86-119`).
- **Timing.** About one certificate per 30 blocks (≈ 9 min; `data/mainnet-artifact_cardano-transactions.json`).
  Initiated to sealed ≈ 54 s (`data/mainnet-certificates.json`). The open message lasts 600 s.
- **Verified:** one full range plus its map leaf against a real proof and cert (§1.3). Not verified: a
  full mainnet root from genesis. That needs the whole history (§6).

**Bean today.**
- Exists:
  - Part keys (`ProtocolMessage.java:48-61`).
  - MMR.
  - Per-tx ids (`B:ledger-conway/.../api/LedgerTransactionProjection.java:327`,
    `B:ledger-byron/.../api/ByronTransactionProjection.java:114`).
  - Blocks: settled in `ImmutableDb` (deeper than k, never rolled back,
    `B:storage/.../ImmutableDb.java:31-54`); recent in `VolatileDb`.
- Missing:
  - Block-range root store.
  - Tail computation over the volatile chain.
  - Map root.
  - CTx beacon from the volatile tip. The signer is wired with `tip = Optional::empty`
    (`B:.../mithril/MithrilSignerService.java:161-163`) and only `chainDb.immutable()`
    (`B:.../BootServices.java:353-362`).
  - `protocol-configuration/{E−1}` client.
  - Wire JSON.
  - Loop arm.
- **Data bean does not keep today:** per-range roots from block 0 (927,755 on mainnet), and, on a
  snapshot-booted node, **any** pre-snapshot block, so it cannot compute them.

**Unverified:**
- `ByronTransactionProjection.txId` equals pallas' Byron tx hash.
- Bean's per-block tx enumeration includes `is_valid=false` txs.
- Bean's `blockNo` equals `multi_era_block.number()` for every era. EBBs carry no txs, but they must
  not shift range boundaries.

### 3.3 CardanoDatabase (CDB)

**Upstream (exact).**
- **Beacon.** `CardanoDbBeacon{epoch: time_point.epoch, immutable_file_number: last completed immutable
  file}` (`U:…/signed_entity_config.rs:93-95`).
  - "Last completed" = highest file number on disk − 1
    (`U:internal/cardano-node/mithril-cardano-node-internal-database/src/immutable_file_observer.rs:49-58`;
    `…/entities/immutable_file.rs:152-170`).
  - The epoch is part of the beacon: (658, 9224) and (659, 9224) are two artifacts
    (`data/mainnet-artifact_cardano-database.json`).
- **Message part.** `cardano_database_merkle_root`, plus the seed parts
  (`U:…/mithril-cardano-node-internal-database/src/signable_builder/cardano_database.rs:36-65`).
- **Tree.** `MKTree`.
  - Leaves = ASCII `hex(SHA-256(file bytes))` of **every** immutable file (`.chunk`, `.primary`,
    `.secondary`) with number ≤ beacon.
  - Order = (number, path) (`U:…/digesters/cardano_immutable_digester.rs:119-141`;
    `U:…/digesters/immutable_digester.rs:76-107`; `…/entities/immutable_file.rs:126-134,192-196`).
- **Partial-store behaviour (code read).** `list_immutable_files_to_process` keeps whatever files
  exist ≤ N. It fails only if the highest is < N. It does **not** check that the files start at 0
  (`U:…/cardano_immutable_digester.rs:144-168`). A stock signer on a partial store would therefore
  sign a different root. Per §2.4 the result is a 500 or a silently dropped buffered signature. This
  is not observed live; it follows from the code. A stock cardano-node restored from Mithril holds
  the full immutable set, so upstream does not meet this case in practice.
- **Timing.** One per immutable file ≈ every 6 h (`data/mainnet-artifact_cardano-database.json`).
  The open message lasts 600 s.
- **Verified:** the root formula against the 27,702 published digests (§1.3).

**Bean today.**
- Implemented: `MithrilImmutableDigester` (reconstruct trio, SHA-256, MMR) and
  `LiveSignerContext.cardanoDatabaseMerkleRoot` (`B:.../mithril/LiveSignerContext.java:125-135`).
  - Signable beacon = settled-tip chunk − 1 (`:137-143`). That matches upstream "last completed" if
    bean's immutable tip sits in the same chunk as cardano-node's (unverified; §8).
  - The digester refuses a range whose first chunk lacks its opening block (class doc,
    `B:.../mithril/MithrilImmutableDigester.java:46-55`). That is the cause of
    `CARDANO_DATABASE_UNAVAILABLE` on node-1.
- **No digest cache** (code read). Each attempt re-reconstructs and re-hashes `[0, N]`. On a mainnet
  from-genesis store that is ≈232.8 GB per attempt. The cost is **not measured**; instrument first.
- Byron/EBB byte-exact reconstruction is an open residual (`B:lode/plan/bean-native-mithril.md:299-305`,
  REVIEW OQ-1a). It is only needed if digests are reconstructed from bean's own Byron blocks.
- **Data bean does not keep today:** for a snapshot-booted node, any pre-snapshot block, so no
  digests for files `0 … first-complete-chunk − 1`. For every node: a persistent per-file digest cache.

---

## 4. CardanoDatabase on a snapshot-booted node: options

Facts:
- Mainnet history = 9,234 chunks (0…9233) = 27,702 files.
- Uncompressed immutable bytes ≈ `average_size_uncompressed 25,215,919 × 9,234` = **232.8 GB**.
  `total_db_size_uncompressed 235,360,448,227` includes ancillary 2,541,867,279
  (`data/mainnet-cdb-9233.json`).
- Digests the signer needs = 27,702 × 32 B ≈ **0.9 MB**.
- The CDN serves each chunk trio at
  `…/cardano-database/immutable/{n}.tar.zst` (`data/mainnet-cdb-9233.json`).
- Seven HEAD samples are 1.8–8.2 MB compressed (`data/mainnet-cdn-immutable-sizes.txt`). Total
  download is **estimated** at tens of GB. This is a sample-based estimate, unverified.

| Option | What bean does | Disk | Network | Independence / trust | Notes |
|---|---|---|---|---|---|
| **A. Stream Mithril CDB archives, keep digests only (RECOMMENDED)** | For n in 0…(first own complete chunk − 1): download `n.tar.zst`, SHA-256 the three files, parse blocks (tx hashes for CTx, §5), check the block hash chain, drop the bytes | ≈0.9 MB digests + ≈37 MB CTx roots | ≈ tens of GB once (est.) | Bytes are checked two ways: (1) against the **certified** digest list, whose MMR root bean already verifies under the certificate chain; (2) **independently**, by hash-chain linkage of the last backfilled block to bean's own snapshot anchor block (`prev_hash`). So bean attests to bytes it has verified, not to the aggregator's word | Avoids the Byron reconstruction residual: original files are hashed as downloaded. One pass also feeds CTx. Resumable per chunk |
| B. Same download, **keep** the files (or ingest into ImmutableDb) | As A, plus retain bytes | +≈232.8 GB (uncompressed; bean's segment-format size unverified) | same | same | Turns node-1 into a full archive. Disk risk: darwin-2 already hit 99.5 % full (memory note). Only worth it if bean must also serve historic blocks |
| C. Backfill from peers (BlockFetch from genesis) | Fetch 14 M blocks, rebuild trios with `ImmutableFileReconstructor`, hash | digests only (stream) or +≈232.8 GB | ≈232.8 GB+ (uncompressed blocks) | Fully independent of Mithril | Needs **byte-exact Byron/EBB trio reconstruction** (open OQ-1a). Heaviest network. Peer load |
| D. Trust the aggregator's digest list for pre-snapshot files | Fetch `GET /artifact/cardano-database/digests` and verify its root against the certified root | ≈0.9 MB | 3.2 MB | Bean would sign digests it never computed. This defeats independent attestation | Cheapest. A policy question for the owner; not recommended as the default |
| E. Re-sync bean from genesis | Full node sync | +≈232.8 GB | full chain | Fully independent | Also gives CTx history for free. Days of sync (unmeasured) and same Byron residual for CDB |

Upstream behaviour with partial stores: see §3.3. No stock path supports a partial store. Option A is
bean-specific.

---

## 5. CardanoTransactions data needs (all nodes) and backfill

### 5.1 What must persist

A **range-root table**. One fixed record per non-empty 15-block range: `u64 start ‖ 32-byte root`
(40 B). It covers every range whose end ≤ bean's **settled** block number + 1.
- Mainnet now: 927,755 × 40 B ≈ **37.1 MB** (§1.3).
- Growth: about 9,139 blocks/epoch ÷ 15 ≈ 610 records/epoch ≈ 24 KB/epoch (from
  `data/koios-epoch-info-txcount.json` epoch 659).

Plus **MMR peaks** over the master-map leaves for that settled prefix: at most about 20 × 32 B,
checkpointed with the table.

### 5.2 What is computed per signature (not persisted)

The **tail**: ranges between the settled frontier and `bn`.
- Bean's settled store is k = 2,160 blocks behind the tip and the beacon is tip − 100. So the tail is
  at most about 2,060 blocks = at most 138 ranges.
- About 17 k tx hashes at epoch-659's mean of 8.25 tx/block (`koios-epoch-info-txcount.json`), read
  from the volatile chain on the selected fork.
- Root = copy of the persistent peaks + append the tail leaves + bag.
- Benefit: the persistent store never sees a rollback (bean's ImmutableDb is never rolled back,
  `B:storage/.../ImmutableDb.java:31`). This replaces upstream's rollback deletion logic
  (`U:…/cardano_transaction_repository.rs:402-409`).

### 5.3 Range finalisation rule

A range [s, s+15) becomes persistent only when `s+15−1 ≤ settled tip block number`. Empty ranges
produce no record, matching upstream `:127-129`.

### 5.4 Backfill

- From-genesis node: one streaming pass over its ImmutableDb.
- Snapshot-booted node: the Option A pass of §4, shared with CDB.
- Cost driver: 124,286,726 tx hashes (sum of Koios `epoch_info.tx_count`, epochs 0–659,
  `data/koios-epoch-info-txcount.json`) from 14,022,924 blocks. Storing raw hashes instead would be
  ≈4.0 GB (124.3 M × 32 B). The plan does **not** store them.

---

## 6. Verification strategy

1. **Golden vectors (offline, upstream):**
   - MKTree `golden-1..5` (`U:…/merkle_tree.rs:457-466`).
   - Register-signature JSON golden (`U:…/messages/register_signature.rs:168-179`).
   - `BlockRange` key / `BlockRangesSequence` unit cases (`U:…/block_range.rs`, tests module).
   - `compute_block_number_to_be_signed` cases (`U:…/signed_entity_config.rs:327ff`).

   Upstream CTx / CSD signable-builder tests are mock-based, not goldens (`U:…/signable_builder/cardano_transactions.rs:117-153`).
2. **Real-data vectors (offline, saved under `data/`)** become bean regression tests:
   - CSD(658) root from `mainnet-csd-658.json`;
   - CDB(659, 9233) root from `mainnet-cdb-digests-latest.json`;
   - CTx range [14022495, 14022510) sub-root, master leaf, and proof verification from
     `koios-block-txs-…` + `proof-decoded.json`;
   - 22 `signed_message`s.

   The Python scripts in `data/scripts/` are the reference oracles.
3. **Bean-state vs published (offline, against a node snapshot):**
   - Bean's epoch-659 `mark` snapshot vs `mainnet-csd-658.json` (value for value).
   - Bean's per-file digests vs `mainnet-cdb-digests-latest.json` (per file, for the post-snapshot
     chunks bean holds; localises any mismatch to one file).
4. **Live shadow mode (read-only, before any signature).** For every sealed certificate of each type
   (`GET /certificates`), bean computes the message for that certificate's beacon and compares part by
   part with `protocol_message.message_parts`. It logs MATCH/MISMATCH. Notes:
   - CTx: bean needs the tail at that beacon, so compare at sealing time (within minutes).
   - CSD: once per epoch.
   - CDB: every ≈6 h.
5. **Full CTx root proof.** The first full-history root bean computes must equal a real certificate's
   `cardano_transactions_merkle_root` at the same `bn`. Spot proofs (`/proof/cardano-transaction`, ≤100
   hashes per request, `data/mainnet-root.json`) localise a mismatch to a block range.

---

## 7. Draft plan

### 7.1 Phases

| Phase | Scope | Exit gate |
|---|---|---|
| **M0 Instrument + shadow harness** | Per-entity timers (default-off flag); `ShadowComparator` (fetch sealed certs, compare parts); outcome metrics; per-beacon attempt ledger | Shadow logs MSD MATCH on mainnet for one epoch (MSD message already signed today) |
| **M1 CSD** | `markSnapshot(epoch)`; CSD builder; wire; loop arm (behind flag) | Offline: bean σ-mark == `mainnet-csd-658.json`; root == `64cf7a69…`. Live shadow MATCH on preprod and mainnet for ≥2 epochs, then enable signing on preprod, then mainnet |
| **M2 CTx store + tail** | Range-root table + peaks (settled); tail from volatile chain; beacon from volatile tip; `protocol-configuration/{E−1}`; wire; loop arm | Offline real-data vectors green. From-genesis preprod node: full root == a real preprod cert. Shadow MATCH ≥ 1 day on preprod, then mainnet |
| **M3 History backfill (shared)** | Option A streaming backfill: download, verify (certified digests + hash-chain link), digest + tx-hash extraction, resumable cursor | Mainnet snapshot node: CTx root == real cert; CDB digests == published list for all 27,702 files |
| **M4 CDB digest cache** | Persistent per-file digests; incremental append per new sealed chunk; digester reads cache + reconstructs only new chunks | Measured per-attempt cost (M0 timers) before vs after; shadow MATCH on next CDB certs |
| **M5 Rollout** | Flags per entity; preprod (same aggregator build `0.9.22+3f6cb73`, k=5, m=100) then mainnet | Accepted signatures (HTTP 201) and MATCH counters, no regressions in forge/MSD |

Order rationale: CSD first (no new data, one per epoch, 30-min window). CTx and CDB both depend on
M3 for a snapshot node. M4 is gated on M0 measurements, per the instrument-first rule.

### 7.2 Components and interfaces (names indicative)

- `EntityMessageBuilder` (one per type): `ProtocolMessage entityParts(beacon)` → merged with
  `SeedParts`. It reuses `MithrilSingleSignature.build` and the existing seam (`LiveSignerContext`).
- `CardanoStakeDistributionSource.markSnapshot(long epoch) → SortedMap<String bech32, Long>`. It reads
  `LedgerState.stakeSnapshots().mark()` under the same monitor `SnapshotNodeQueryState` uses
  (`:472-489`).
- `TxRangeRootStore`:
  - `append(start, root)` and `peaks()`;
  - `settledEnd()`;
  - `rootWithTail(List<(start, root)> tail)`.
- `VolatileTxTail.ranges(settledEnd, bn)`: reads the selected chain's volatile blocks.
- `ImmutableDigestCache`: `digest(fileNo, kind)`, `append(chunkNo, 3×sha256)`, `contiguousFrom0()`.
- `HistoryBackfill`: `run(fromChunk, toChunk)`, with a resumable cursor. It feeds
  `ImmutableDigestCache` and `TxRangeRootStore`.
- `SignerAggregatorClient` additions: `protocolConfiguration(epoch)` and `certificates()` (shadow).
- Wiring: pass the volatile tip and `ChainDb` (not only `immutable()`) into `MithrilSignerService`
  (`B:.../BootServices.java:353-362`).

### 7.3 Storage formats (under `<db>/mithril/`)

- `ctx-ranges.bin`: header (magic, version, network magic, `BlockRange.LENGTH=15`), then fixed 40-B
  records ascending by start. A companion `ctx-ranges.ckpt` holds (record count, settledEnd, peaks,
  CRC). Append-only. Truncate to the checkpoint on open.
- `cdb-digests.bin`: header, then per chunk 3 × 32-B SHA-256 (chunk, primary, secondary) at offset
  `chunkNo × 96`. Contiguity from chunk 0 is explicit (the count).
- `backfill.cursor`: last fully processed chunk plus its last block hash (for hash-chain linkage).

### 7.4 Resource bounds (mainnet)

| Item | Value | Source |
|---|---|---|
| Range-root table | ≈37.1 MB (+≈24 KB/epoch) | §1.3, §5.1 |
| Digest cache | ≈0.9 MB (+96 B per 6 h) | 27,702 × 32 B |
| Tail per CTx signature | ≤ ≈2,060 blocks, ≈17 k hashes | §5.2 |
| Backfill read | ≈232.8 GB uncompressed; download tens of GB (est.) | §4 |
| Backfill hashing | 124.3 M tx hashes; 27,702 file SHA-256 over 232.8 GB | §5.4, §4 |
| CTx signing cadence | ≈ every 9–10 min | §3.2 |

### 7.5 Failure modes and containment

- **Never block forging or MSD.**
  - Each entity stays isolated per tick, as today (`B:MithrilSignerLoop.java:37-55,486-488`).
  - Backfill and CTx tail work run on their own virtual thread with a CPU and IO budget.
  - A missing or partial store gives `*_UNAVAILABLE`, never ERROR loops.
- **Wrong message.** The aggregator returns 500, or buffers and drops (§2.4). Policy:
  - At most one POST per (type, beacon) for 5xx.
  - Retry only on network errors.
  - After sealing, the shadow comparator flags MISMATCH and **auto-disables that entity** until restart
    or operator action. MSD is unaffected.
- **Beacon skew.** Bean's tip is a few blocks or one chunk off the aggregator's. The result is 410
  (already certified) or 202 (buffered). Both are terminal for that beacon. The next beacon follows.
- **Epoch boundary.** CSD waits for bean's ledger to fold into C. CDB/CTx beacons carry the epoch.
- **Disk.** Pre-flight free-space check before backfill. Abort below a floor. Option A retains no
  bytes.
- **Restart.** Checkpointed stores plus a resumable cursor. A per-beacon signed ledger prevents
  duplicates (like upstream `SignedBeaconStore`, `U:…/certifier.rs:41-53`).
- **Rollback.** The persistent stores hold settled data only. The tail is recomputed per signature on
  the selected fork.

### 7.6 Observability

- Per-entity outcome transitions at INFO (existing pattern, `MithrilSignerLoop.tick`).
- Counters: signed / lottery-lost / 201 / 202 / 410 / 5xx per entity.
- `shadow_match` / `shadow_mismatch` per entity, with the first differing part logged.
- Backfill progress (chunk n / 9233, bytes, rate).
- Store sizes.
- M0 timers: tail build, map root, digest per attempt, mark-snapshot read.

### 7.7 Rollout

1. Shadow on release-preprod (same build as mainnet; `data/release-preprod-status.json`).
2. Sign on preprod.
3. Shadow on mainnet.
4. Sign on mainnet, per entity behind flags.

Preprod and preview also sign `CardanoBlocksTransactions` (`data/release-preprod-root.json`), which
mainnet does not yet do (`data/mainnet-root.json`). Leaves differ (blocks + txs,
`U:mithril-common/src/entities/cardano_block_transaction_mktree_node.rs:86-130`), and the message
adds `cardano_blocks_transactions_block_number_offset`
(`U:mithril-common/src/signable_builder/cardano_blocks_transactions.rs:131-142`). Keep the range store
format versioned so a second leaf kind can be added. This is out of scope for this plan.

### 7.8 Risks

- Byron tx-hash parity and Byron/EBB block numbering (unverified, §3.2).
- Bean `mark` vs aggregator CSD set mismatch (unverified, §3.1).
- Beacon parity of bean's settled frontier with cardano-node's immutable tip (unverified, §3.3).
- Trust policy for pre-snapshot history (Option A vs D, §4).
- Signature diffusion is moving to DMQ (`U:mithril-signer/src/services/signature_publisher/dmq.rs`).
  The HTTP path is still current at 0.1.68; future work.
- `testing-preview` already runs api 0.1.71. Re-pin before the next mainnet aggregator upgrade.

---

## 8. Unverified items (explicit)

1. Bean's `mark().stakeByPool()` at epoch 659 == `mainnet-csd-658.json` (2,673 pools, `mark > 0`).
2. `ByronTransactionProjection.txId` == pallas Byron tx hash, and bean enumerates `is_valid=false` txs.
3. Bean's settled frontier lands in the same chunk as cardano-node's immutable tip (CDB beacon parity).
   Also whether `observed − 1` always equals upstream "highest on disk − 1".
4. Total compressed size of the 9,234 CDN archives (7 samples only).
5. Bean's on-disk size for a full mainnet history in its segment format.
6. The per-attempt cost of the current uncached CDB digest on a from-genesis mainnet store (code read
   only; not measured).
7. A full mainnet CTx root from genesis computed by any independent tool (only one range verified).
8. The upstream partial-store signer behaviour (code-derived, not observed).

## 9. Open questions for the owner

1. **Trust policy for pre-snapshot history.** Is Option A (CDN archives, checked against certified
   digests **and** hash-chain linked to bean's own anchor) acceptable for attestation? Or must bean
   fetch blocks from peers (Option C/E)? Is Option D (sign the aggregator's digests) ever acceptable?
2. **Disk on node-1.** Digest-only (≈40 MB total), or retain full history (+≈232.8 GB)? darwin-2 has a
   recorded full-disk incident.
3. **Backfill window.** What bandwidth (tens of GB, estimated) and CPU budget can node-1 spend? Should
   backfill run on node-1 or on a separate host, with the stores copied over?
4. **Seed-part independence.** Bean reads `next_aggregate_verification_key`/`next_protocol_parameters`
   from the aggregator's certificate (`B:.../mithril/LiveSignerContext.java:238-254`). Upstream
   computes them locally from its epoch service. Should bean switch to local computation as the
   primary source (it already has the fallback, `:265-304`)?
5. **Wrong-message policy.** Is "one POST per beacon on 5xx, auto-disable the entity on shadow
   MISMATCH" acceptable?
6. **Scope.** Include `CardanoBlocksTransactions` (enabled on preprod/preview, not mainnet) now, or
   later?
7. **Rollout gate.** How long must shadow mode MATCH on preprod and on mainnet before signing is
   enabled per entity?
