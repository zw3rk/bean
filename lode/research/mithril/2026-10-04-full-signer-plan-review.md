# MITHRIL-PLAN-REVIEW — adversarial review of `MITHRIL-PLAN-DRAFT.md` (2026-10-04)

Reviewer: independent Claude agent. Read-only: no bean code changed, no push, no ssh, no live system
touched. Network use: the PUBLIC mainnet aggregator (`/proof/cardano-transaction`, `/certificate/{hash}`),
the public CDN (HEAD only) and public Koios. Everything I fetched is saved under
`$G/../review-mithril/` (`R:` below). Other prefixes as in the plan: `U:` mithril @ `3f6cb73f`,
`P:` pallas @ `v1.3.0`, `B:` bean @ `fb6b665f1`, `data/` = `$G/data/mithril/`.

## 0. Verdict

**Sound with changes.** Every protocol-message formula in the plan re-derives correctly from upstream,
and I extended the empirical proof to the Byron era (a real Byron-era range reproduces a live mainnet
certificate root, `R:byron_range_check.out`). The plan is honest about what it has not verified. What
must change before implementation:

1. The **CSD "cheap" claim rests on a precondition the repo itself documents as false** (B2: bean's σ
   differs from the aggregator's recorded stakes "at the ppm level"). It is probably an epoch-offset
   artefact in that old comparison, not a σ bug — but it must be settled offline before M1 (H1).
2. The **CDB digest cache is a correctness requirement, not a measurement-gated optimisation**: the
   open message seals ~60 s after it opens; 232.8 GB cannot be hashed in that window (H2).
3. The plan has **no latency budget for CTx**. Measured open→seal is 48–114 s; bean's tick is 30 s (H3).
4. Option A's "independent attestation" holds only for the `.chunk` files unless the index files are
   also reconstructed; the backfill itself provides the fixture that closes OQ-1a (M1).
5. Two latent bugs in the code the plan builds on: the local `next_protocol_parameters` fallback and
   the lottery parameters use the **registration** (E+2) parameters, not upstream's "next" (E+1) /
   current ones (M2).

No Blocker. Nothing in the plan endangers block production or the MSD signature **if** the containment
rules in §7.5 are implemented as written plus the additions in §4 below.

---

## 1. What I re-derived and confirm (correctness)

| Item | Upstream source (verified by reading) | Plan | Status |
|---|---|---|---|
| CSD beacon = `epoch.previous()`; signed in e+1 | `U:mithril-common/src/entities/signed_entity_config.rs:61-63`; `U:.../signed_entity_type.rs:100-103` | §3.1 | ✓ |
| CSD leaf `format!("{pool_id}{stake}")`, `MKTree`, BTreeMap (bech32 string) order | `U:mithril-common/src/signable_builder/cardano_stake_distribution.rs:24-36,54-62` | §3.1 | ✓ |
| CSD stake = `GetStakeSnapshots` `snapshot_mark_pool`, **only `> 0`**, keyed bech32 | `U:internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/pallas_observer.rs:213-235` | §3.1 | ✓ |
| Store written at `epoch+1`, read at `e+2` ⇒ CSD(e) = mark observed during e+1 = stake at end of e | `U:mithril-signer/src/runtime/runner.rs:250-272`; `U:mithril-common/src/entities/epoch.rs:42-44,94-97` | §3.1 | ✓ |
| CTx beacon `⌊(tip−sp)/step'⌋·step' − 1`, `step' = max(⌊step/15⌋·15, 15)`, from the **volatile** tip (`GetChainBlockNo`) | `U:.../signed_entity_config.rs:64-77,132-157,189-197`; `U:.../pallas_observer.rs:314-334` | §3.2 | ✓ |
| Root = MKMap over legacy block-range roots with `start < bn`, ordered `start, end` | `U:internal/mithril-persistence/src/database/query/block_range_root_legacy/get_block_range_root.rs:20-27,51`; `U:mithril-common/src/signable_builder/cardano_transactions.rs:27-47,69-92` | §3.2 | ✓ |
| Importer: ranges from 0, `BlockRangesSequence(0..=bn)` ⇒ `end = start(bn+1)`; empty ranges skipped | `U:.../chain_importer/block_ranges_importer.rs:100-157`; `U:.../block_range.rs:161-182` | §3.2 | ✓ (`start<bn` ≡ `end≤bn+1` because `bn ≡ 14 mod 15` always) |
| Per-range leaf = ASCII lowercase hex tx hash, order `(block_number, transaction_hash)` | `U:mithril-common/src/entities/cardano_transaction.rs:48-52`; `U:.../query/cardano_transaction/get_cardano_transaction.rs:47-58,81` | §3.2 | ✓ |
| Map leaf = `Blake2s256("{start}-{end}" ‖ sub_root)`; sorted insert | `U:internal/mithril-merkle-tree/src/merkle_map.rs:50-65,94-106`; `U:.../block_range.rs:137-146` | §3.2 | ✓ |
| Tx set: every body incl. `is_valid=false`; EBB has none; hash = body `original_hash`, Byron = `transaction.original_hash()` | `P:pallas-traverse/src/support.rs:5-43`; `P:.../block.rs:126-146`; `P:.../tx.rs:106-113`; `U:.../entities/scanned_block.rs:38-50` | §3.2 | ✓ |
| Block number = header field (Byron/EBB `difficulty`) | `P:pallas-traverse/src/header.rs:43-55` | §3.2 "unverified" | ✓ now **empirically verified** (§1.1) |
| CDB beacon = (`time_point.epoch`, last completed = highest−1) | `U:.../signed_entity_config.rs:93-95`; `U:.../immutable_file.rs:152-170`; `U:.../immutable_file_observer.rs:49-58` | §3.3 | ✓ |
| CDB leaves `hex(SHA-256(file))`, order `(number, path)`, partial store not detected | `U:.../digesters/immutable_digester.rs:76-107`; `U:.../entities/immutable_file.rs:192-196`; `U:.../digesters/cardano_immutable_digester.rs:119-141,144-168` | §3.3 | ✓ |
| MSD entity part is empty; seed parts = next AVK, next params, current epoch | `U:mithril-common/src/signable_builder/mithril_stake_distribution.rs`; `U:.../signable_builder_service.rs:150-185` | §2.2 | ✓ |
| `signed_message` = SHA-256 over `(key‖value)` in `ProtocolMessagePartKey` declaration order; bean's `PartKey` order identical | `U:mithril-common/src/entities/protocol_message.rs:99-139,258-265`; `B:node-diagnostics/.../mithril/ProtocolMessage.java` enum | §1.3 | ✓ |
| MMR model (raw leaves, `Blake2s(l‖r)`, right-to-left bagging) = `B:.../mithril/MithrilMmr.java` | `data/scripts/mmr_check_lib.py`; both real proofs | §1.3 | ✓ |
| HTTP: 201 registered / 202 buffered / 410 certified or expired / 400 unauthenticated / 404 not found / **500 invalid** | `U:mithril-aggregator/src/http_server/routes/signatures_routes.rs:112-151` (`Some(_) \| None => server_error`) | §2.4 | ✓ |
| Buffered sigs replayed on open-message creation, invalid skipped | `U:.../certifier/buffered_certifier.rs:43-82,91-119` | §2.4 | ✓ |
| Timeouts 3600/1800/600/600 s | `U:.../signed_entity_type.rs:145-154` | §2.5 | ✓ |
| Wire shapes `{"CardanoStakeDistribution":E}`, `{"CardanoTransactions":[E,bn]}`, `{"CardanoDatabase":{...}}`; `signed_message` required | `U:mithril-common/src/messages/register_signature.rs:14-35`; `data/mainnet-cert-*.json` | §2.6 | ✓ |
| Allowed types + CTx config from `/protocol-configuration/{E−1}` (`aggregation_epoch = E + SIGNER_RETRIEVAL_OFFSET`) — aggregator uses the same provider | `U:internal/mithril-protocol-config/src/http.rs:63-100`; `U:mithril-signer/src/services/epoch_service.rs:196-247`; `U:mithril-aggregator/src/services/epoch_service.rs:292-360` | §2.3 | ✓ |
| openapi 0.1.68 → 0.1.71 drift | `git diff 3f6cb73f bdeaceb8 -- openapi.yaml` | §7.8 | **additive only** (two optional endpoint fields; gzip→zstd examples). `CardanoTransactions` at `unstable` still uses `LegacyBlockRangeRootRetriever`. Low risk. |

### 1.1 Extended empirical check — a Byron range (`R:byron_range_check.py`, `R:byron_range_check.out`)

Range `[1500000, 1500015)` (Byron epoch 69): 10 Koios tx hashes (`R:koios-byron-block-txs-1500000.json`)
ordered `(block_height, tx_hash)` → sub-root `32793c8e…` **==** the aggregator's sub-proof root;
`Blake2s256("1500000-1500015" ‖ sub_root)` **==** the published master leaf (MMR position 188,753);
master root **==** certificate `8c5a78ea…` `cardano_transactions_merkle_root` for beacon
`[659, 14022689]` (`R:mainnet-cert-byron-proofanchor.json`). Master MMR size 1,855,509 ⇒ 927,759
non-empty ranges at bn 14,022,689 (4 more than the plan's 927,755 at 14,022,629 — 60 blocks = 4
ranges, consistent).

This settles two of the plan's §8 unverified items at the model level:
- **Byron tx hash** = Blake2b-256 of the verbatim `Tx` body (what Koios/db-sync store). Bean's
  `B:ledger-byron/.../ByronTx.java:40,128` computes exactly `Blake2b256(verbatim tx bytes)`.
- **Byron block numbering** = header `difficulty` = Koios `block_height`. Bean's chain-sync header
  decoder parses it (`B:network-protocols/.../chainsync/EraHeaderPoint.java:160-165`). EBBs cannot
  shift ranges: numbering is a header field, not a position.

What remains unverified for bean is only byte-exactness of bean's own decode on real Byron blocks (a
unit test on a real block; the backfill's first chunk is the fixture).

### 1.2 Timing (from `data/mainnet-certificates.json`, `data/mainnet-cert-*.json`)

| Type | open → sealed | cadence |
|---|---|---|
| CardanoTransactions (n=20) | **47.8 – 113.8 s** | every 30 blocks ≈ 9–10 min |
| CardanoDatabase (n=2) | 59.6 s | ≈ every 6 h; also re-signed with the new epoch at a boundary |
| CardanoStakeDistribution (n=1) | 60.5 s | once per epoch, ≈ 8 min after the boundary (after MSD) |

The aggregator works on **one** open message at a time, in enum order
(`U:mithril-aggregator/src/runtime/runner.rs:207-237`), so these windows are the whole budget a
signer has after creation; signatures sent *before* creation are buffered and replayed.

---

## 2. Findings, ordered by severity

### Blocker — none.

### High

**H1 — CSD precondition contradicted by the repo's own evidence (B2); must be settled before M1.**
Plan §0 and §3.1 call CSD "cheap" because bean already holds the `mark` snapshot. But
`B:lode/plan/bean-native-mithril.md:633-638` and `B:.../mithril/LiveSignerContext.java:144-150`
record that "bean's own σ differs from the recorded stakes at the ppm level" (B2), which is why the
AVK is built from `/signers/registered/{e}` and never from bean's σ. If that is a real σ discrepancy,
CSD can never match. My reading is that B2 compared the wrong generations: `stakeDistribution(652)` is
the *leadership* stake for 652 (snapshot at the end of 650), while `/signers/registered/650` recorded
the aggregator's stake store at 651 = mark during 650 = snapshot at the end of **649**. One epoch of
stake drift is ~10²–10³ ppm, matching the note. But this is not proven. The plan's §8.1 offline test
(bean's epoch-659 `mark().stakeByPool()` vs `data/mainnet-csd-658.json`, 2,673 pools, `>0` filter) is
therefore a **hard gate, run before any M1 code**, and the plan should (a) pin the generation
explicitly — CSD(C−1) at current epoch C = the `mark` arm of `poolDistributionForEpoch(C+1)`
(`B:.../mithril/BeanMithrilChainObserver.java:30-46`), and (b) explain B2 either way in the plan.
Also note `SnapshotNodeQueryState.stakeSnapshots` reads under the fold's monitor
(`B:node-app/.../localclient/SnapshotNodeQueryState.java:472-489`); copy the map inside the gate,
build the tree outside it.

**H2 — the CDB digest cache (M4) is a hard requirement, not "gated on M0 measurements".**
The CDB open message seals ≈60 s after creation (§1.2). The uncached digester re-hashes
`[0, N]` = 232.8 GB per attempt (`B:.../mithril/LiveSignerContext.java:125-135`,
`MithrilImmutableDigester.digest`); that needs ≥3.9 GB/s sustained read — not a measurement question.
Upstream caches (`U:.../cardano_immutable_digester.rs:119-141` `update_cache`). Worse, in the current
loop the beacon is marked only on submit (`B:.../mithril/MithrilSignerLoop.java:628-707`,
`lastSignedImmutableFile` set in `submitSignature`), so on `LOTTERY_LOST` or a 5xx a from-genesis node
would redo the full digest **every 30-s tick** for the ~6 h the beacon lasts. Not observed today only
because node-1 bails out early (snapshot store). Fix: M4 is a prerequisite of CDB signing (fold it into
M3's exit gate), keep the M0 timers for before/after numbers, and mark the beacon as handled on
lottery-lost as upstream does (`U:mithril-signer/src/services/certifier.rs:124-148` marks even when
"NO single signature to send").

**H3 — no CTx latency budget.**
Open→seal is 48–114 s (§1.2); bean's tick is 30 s (`B:.../mithril/MithrilSignerLoop.java:280-281`),
plus `/epoch-settings`, `/certificate` and `/signers/registered` round-trips per tick. Expected
beacon-visible→POST latency is ~15–40 s; the tail of the distribution will miss certificates, and a
missed beacon is invisible (410 looks the same as "late"). Add to M0: a `beacon_visible→posted`
timer and a `410_after_201_eligible` counter; make the CTx arm event-driven on tip change
(`B:storage/.../ChainDb.java:697,719` `tipVersion`/`awaitTipChange`) or ≤5 s cadence; cache the
epoch's seed parts (constant within the epoch) instead of refetching certificates per attempt
(§2.1 of the plan says "the signer never polls", but bean's `openSeedParts` does, at every attempt).

### Medium

**M1 — Option A's independence claim covers `.chunk` only; use the backfill to close OQ-1a.**
Hash-chain linkage authenticates block bytes, hence the `.chunk` file (a concatenation of blocks —
also check the framing is exactly that). The `.primary`/`.secondary` index files are **not** covered
by the chain; they can only be authenticated by reconstruction (`ImmutableFileReconstructor`), which
is unverified for Byron/EBB (OQ-1a, `B:lode/plan/bean-native-mithril.md:299-305`). So as written, 2/3
of the leaves for chunks 0–207 are attested on the strength of the certified digest list alone. The
downloaded `00000`–`00207` trios are precisely the "vendored real Byron+EBB trio" OQ-1a asks for:
retire OQ-1a from the first downloaded chunk, then reconstruct and compare all three files during
backfill; the digest list becomes an early-abort cross-check, not a trust source. Also verify the first
downloaded block against the configured genesis hash, not just the anchor linkage.

**M2 — latent parameter-epoch bugs in the code the plan builds on.**
Upstream's `next_protocol_parameters` are the parameters for signing at **E+1** (signer: protocol
initializer stored at `next_signer_retrieval_epoch = E`, `U:mithril-signer/src/services/signable_builder/signable_seed_builder.rs:142-160`;
aggregator: `configuration_for_next_aggregation`, `U:mithril-aggregator/src/services/epoch_service.rs:78-83`
= `/protocol-configuration/{E}`). Bean's local fallback hashes `/epoch-settings.signer_registration_protocol`
(`B:.../mithril/LiveSignerContext.java:294-296`; `B:.../mithril/SignerAggregatorClient.java:147`),
which is the **registration** parameters for E+2 (`U:mithril-aggregator/src/services/epoch_service.rs:86-91`).
The lottery params in `tick()` (`B:.../mithril/MithrilSignerLoop.java:486`) come from the same field,
while the correct ones for signing at E are the ones registered for E (`/protocol-configuration/{E−1}`).
Harmless while mainnet parameters are constant (1944/16948/0.2 for 658–660), wrong the epoch a change
is scheduled. The plan's new `protocolConfiguration(epoch)` client should feed both.

**M3 — backfill/own-store handover is at a 15-block range boundary, not a chunk boundary.**
Chunks are slot-based (21,600 slots); ranges are block-number-based. The range containing bean's
first own block is partially in the archive and partially in bean's store. `HistoryBackfill` must
continue through the end of that range (the archive chunk has those blocks) and `TxRangeRootStore`
must start at the next range; `backfill.cursor` needs `(chunk, last block number, last hash)`. For CDB
the handover chunk (containing the anchor) must come wholly from the archive (plan §4 Option A says
"first own complete chunk − 1" — correct, just make the two handovers explicit).

**M4 — tail reads must be fork-consistent.**
`VolatileDb` is keyed by `blockNo` (`B:storage/.../VolatileDb.java:72,105`) and `switchToFork`
replaces entries (`B:storage/.../ChainDb.java:1216`). A tail read racing a fork switch can mix blocks
from two forks → wrong root → a 500 and a wasted beacon. Walk the tail by hash from the `bn` block
backwards via `prev_hash`, or bracket the read with `tipVersion()` and retry on change. Also handle a
block migrating volatile→immutable mid-read.

**M5 — keep the full range-root table and add `rebuildPeaksAt(prefix)`.**
The plan keeps the table (§7.3) but only motivates the peaks. The table lets the shadow comparator
verify **any** past certificate (re-fold ≤927 k leaves ≈ seconds), not only "at sealing time"
(§6.4), and localises a mismatch to a range with the aggregator's spot proofs. State this; it also
justifies the 37 MB.

**M6 — retention interacts with "from-genesis node: one streaming pass over its ImmutableDb".**
`ImmutableDb` is segment-GC'd under `--history-retention` (`B:storage/.../ImmutableDb.java:47-63`,
ADR-0020); default is archival (`B:node-app/.../HistoryRetention.java:119-125`). The pass is valid
only if `holdsGenesis()` (`B:storage/.../ImmutableDb.java:550-558`); the hash-chain anchor needs the
first retained block. State node-1's flag, make the stores' validity independent of retention (they
are), and build the range table incrementally during any future from-genesis sync so pruning never
races it.

**M7 — "202 is terminal" needs one caveat.**
The buffer is `insert or replace` per `(type, party)`
(`U:mithril-aggregator/src/database/query/buffered_single_signature/insert_or_replace_buffered_single_signature.rs:45`).
A signer two beacons ahead of the aggregator overwrites its own buffered signature and loses the
older beacon. Rare on mainnet (bean is at most a block ahead); worth a counter.

**M8 — wrong-message policy: a single 500 is not a clean signal either.**
Upstream treats 201/202/410 as success and retries everything else
(`U:internal/mithril-aggregator-client/src/query/post/post_register_signature.rs` `handle_response`;
`U:mithril-signer/src/services/signature_publisher/retrier.rs:40-80`; then `KeepState` and recompute
next 5-s cycle, `U:mithril-signer/src/runtime/state_machine.rs:428-475`). A transient aggregator 500
exists too. Recommend ≤3 attempts with backoff per `(type, beacon)`, then stop for that beacon; let the
shadow comparator (not the HTTP code) drive auto-disable; also disable after two consecutive 500s on
the same entity, since 500 is the only live negative signal.

**M9 — `CardanoBlocksTransactions` may reach mainnet sooner than "later".**
Mainnet `protocol-configuration/660` already changes `cardano_blocks_transactions_signing_config` to
`{security_parameter:5, step:15}` (`data/mainnet-protocol-configuration_660.json`) although CBT is
not yet in `available_signed_entity_types`. Versioning the range store for a second leaf kind (plan
§7.7) is the right call; keep OQ6 under review per epoch.

### Low

**L1 — growth and tail numbers were derived from a partial epoch.** `data/koios-epoch-info-txcount.json`
epoch 659 has 9,139 blocks because it was ~2 days old; full epochs 600–658 average **21,243 blocks
and 130 k txs** (6.1 tx/block, not 8.25). So: ≈1,416 records/epoch ≈ 57 KB/epoch (not 24 KB), tail
≈12.6 k hashes (not 17 k). Harmless, but fix the table in §5.1/§5.2/§7.4.

**L2 — CDN total is ≈ 56 GB, not "tens of GB".** 94 HEAD samples every 100 chunks + last
(`R:cdn_sample.sh`, `R:cdn_sample.out`): min 0.81 MB, median 5.0 MB, mean 5.99 MB; Byron chunks ≈ 6.9 MB,
chunks 3001–6000 ≈ 7.7 MB, 6001–9233 ≈ 3.6 MB; mean×9,234 = 55.3 GB, trapezoid 55.7 GB.

**L3 — `is_valid=false` inclusion is code-derived only.** pallas iterates `transaction_bodies`
(`P:pallas-traverse/src/support.rs:5-43`); bean's projection carries `phase2Valid` so it enumerates
them (`B:ledger-conway/.../api/LedgerTransactionProjection.java:163-172,300-323`). Add a regression
with a real invalid tx (from bean's own store) and a `/proof/cardano-transaction` spot check for it.

**L4 — `/epoch-settings` already carries the current CTx signing config.** `message.rs` builds it
from `epoch_service.signed_entity_config()` (`U:mithril-aggregator/src/services/message.rs:171-190`),
i.e. the aggregation config for E — same value as `/protocol-configuration/{E−1}`. Either source is
fine; `/protocol-configuration` is still needed for per-epoch `available_signed_entity_types` and the
parameter fixes in M2.

**L5 — beacon epoch source.** Bean's epoch is the ledger fold position; upstream's is the node tip's
epoch. Skew only at boundaries (202/410). Fine; note it.

**L6 — `CardanoDatabase` artifact timing.** Latest CDB artifact (659, 9233) was created 2026-10-03
21:58 while chunk 9235 should already have been complete by the fetch time; the aggregator lags the
chain by one or two chunks (archive build/upload). Bean's beacon from its own settled tip may be ahead
of the aggregator's open message by a chunk → 202 buffered; harmless, but the plan's "beacon skew"
paragraph should name this direction too.

---

## 3. Completeness — what the signer must do that the plan omits or under-specifies

1. **Per-beacon ledger must record lottery-lost and terminal 4xx**, not only submissions (upstream
   `mark_beacon_as_signed` is unconditional). Prevents recompute storms (H2) and duplicate POSTs.
2. **Epoch-boundary re-sign of CDB**: `(658, 9224)` then `(659, 9224)` — key the ledger on the full beacon
   (plan notes the fact; make the ledger key explicit).
3. **Seed parts per epoch, cached**; and the E+1-vs-E+2 parameter fix (M2).
4. **Allowed-type gating per epoch** via `/protocol-configuration/{E−1}.available_signed_entity_types`
   rather than only `GET /` capabilities (`requireEntityAdvertised`).
5. **Open-message lifecycle facts to encode**: one open message at a time in enum order; expired
   messages are skipped until the beacon moves; buffered replay on creation; `insert or replace` per
   party (M7).
6. **Retry taxonomy** per outcome (M8); count 201/202/410/400/404/500 per entity (plan §7.6 has this).
7. **Handover boundaries** (M3) and **fork-consistent tail** (M4).
8. **CDB incremental path**: after backfill, bean must reconstruct each newly sealed chunk's trio from
   its own blocks and append 3 digests; the plan's §3.3 beacon-parity item (§8.3) is the gate — the
   shadow comparator on the next CDB certificate detects any framing drift immediately.
9. **KES / Mithril key use**: unchanged — registration (KES-signed opcert + BLS vk) is once per epoch
   regardless of entity types (`U:mithril-signer/src/runtime/runner.rs:158-240`); CTx adds ~700 BLS
   signatures/epoch, no key evolution. No new exposure; say so in the plan.
10. **Version pin and re-pin trigger**: diff is additive to 0.1.71 (§1); re-pin when
    `aggregator_node_version` on release-mainnet changes.

---

## 4. Safety

- **Block production / MSD**: the per-tick isolation already exists (`B:.../mithril/MithrilSignerLoop.java:486-488`).
  The new hazards are CPU/IO, not control flow: (a) uncached digest recompute (H2); (b) the backfill —
  56 GB download, 232.8 GB zstd + SHA-256, 14.0 M-block CBOR parse, 124.3 M Blake2b — on a mainnet
  block producer. Recommend running it **off node-1** (OQ3) or, if on node-1, one core, a byte-rate cap
  and a pause around bean's own leader slots (bean knows its schedule).
- **Follow loop**: tail reads are lock-free (`ChainDb.get`, `VolatileDb.get`); the `mark` read takes
  the fold's monitor briefly (H1 note). Nothing blocks the follower if the plan's virtual-thread
  isolation is kept.
- **Storage growth**: 37 MB + 57 KB/epoch; 0.9 MB + 96 B/6 h; one archive at a time (≤20 MB compressed,
  ≈25 MB uncompressed average). Bounded; pre-flight free-space check (plan §7.5) is enough.
- **Rollback**: persistent stores hold settled data only (bean's ImmutableDb never rolls back); bn is
  ≥100 blocks deep, so the tail is practically rollback-free; recompute per signature. Sound.
- **Crash consistency**: append-only + truncate-to-checkpoint is sound. Order per chunk: stores →
  fsync → cursor. The range store may legitimately be ahead of a crash-recovered `ImmutableDb` tip
  (batched fsync); content is still correct because those blocks are settled chain — document the
  relaxed invariant `settledEnd ≥ immutable tip` is possible after recovery.
- **Trust model of the backfill**: sound for `.chunk` via hash chain to the anchor **and** to the
  configured genesis hash; incomplete for index files until M1 is done. Option D (sign the aggregator's
  digests) should remain off by default.
- **Aggregator errors**: 500 vs transient 500 (M8); auto-disable on shadow MISMATCH is right.
- **Key misuse**: none new (§3.9).

---

## 5. Feasibility and cost on mainnet

| Item | Plan | Review |
|---|---|---|
| Range table | 37.1 MB, +24 KB/epoch | 37.1 MB now (927,759 × 40 B), **+57 KB/epoch** (L1) |
| Digest cache | 0.9 MB | ✓ (27,702 × 32 B) |
| Download | "tens of GB (est.)" | **≈ 56 GB** (94-sample estimate, L2). At 100 Mbit/s ≈ 75 min; at 1 Gbit/s ≈ 8 min |
| Hashing | 232.8 GB SHA-256 + 124.3 M Blake2b | ≈ 4 min each at ~1 GB/s/core; zstd decompress ≈ 4–8 min — **not** the bottleneck |
| Parsing | not estimated | Java CBOR parse of 14.0 M blocks / 232.8 GB is the unknown; likely the wall-clock driver (hours). Must be measured in M0 before scheduling |
| CDB per attempt (uncached) | "not measured" | lower bound from arithmetic: minutes at best vs a 60-s window — see H2; measure, but do not gate the cache on it |
| CTx per signature | ≤138 ranges | ≈12.6 k hashes; sub-second. The budget is the 48–114 s window (H3) |

Unmeasured claims that must be measured first (keep the plan's instrument-first discipline): backfill
parse throughput; beacon-visible→POST latency; incremental trio reconstruction time per chunk; the
mark-snapshot read time under the gate.

---

## 6. The plan's open questions — recommendations

1. **Trust policy for pre-snapshot history**: **Option A, with M1's additions** — verify the hash chain
   from the configured genesis hash to the anchor, and reconstruct `.primary/.secondary` from the chunk
   bytes (closing OQ-1a with the downloaded Byron trios). Then bean attests only to bytes it verified;
   the certified digest list is a cross-check. Options C/E add nothing but cost; **Option D never by
   default** (allow it only as an explicit, logged operator override for recovery).
2. **Disk on node-1**: **digest-only (≈40 MB)**. Do not retain 232.8 GB on the host with a recorded
   full-disk incident; serving history is a separate decision.
3. **Backfill window**: **run on a separate host**, copy `ctx-ranges.bin` + `cdb-digests.bin` + cursor,
   and verify on node-1 cheaply: digest cache root == certified `cardano_database_merkle_root`;
   full CTx root == a live certificate at the same bn. Budget on node-1 for the incremental path only.
4. **Seed-part independence**: **keep the current source (certificate / aggregator-recorded round) as
   primary until M1's shadow proves bean's mark == aggregator's recorded stakes for ≥2 epochs**, and fix
   M2 first. Then promote local computation to primary with the aggregator value as cross-check; on
   mismatch **abstain and alert** (an honest upstream signer also fails to co-sign a wrong AVK). Note
   upstream also trusts the aggregator for the next-signer *list* (`/epoch-settings.next_signers`,
   `U:mithril-signer/src/services/epoch_service.rs:273-289`); only stakes are local there.
5. **Wrong-message policy**: accept, amended per M8 (≤3 attempts/backoff per beacon; auto-disable on
   shadow MISMATCH or two consecutive 500s on one entity; manual re-enable or N clean shadow matches).
6. **Scope**: **exclude CBT now**, but version the store for a second leaf kind (plan already says so)
   and re-check mainnet `protocol-configuration` each epoch (M9).
7. **Rollout gate**: preprod — CSD ≥2 epochs MATCH, CTx ≥48 h (~300 certs) with ≥99 % MATCH and the
   latency timer ≤30 s p95, CDB ≥4 beacons MATCH; mainnet shadow — one full epoch per entity (CSD×1,
   CTx×~700, CDB×~20) before enabling that entity; zero MSD regressions and zero forge-path timing
   regressions (M0 timers) throughout.

---

## 7. Parallelisation

**Freeze first (interfaces, one short PR, no behaviour):**
- I1 `EntityMessageBuilder` contract + `SeedParts` provider + new `TickOutcome` values; per-beacon
  ledger API (`handled(type, beaconKey, outcome)`).
- I2 `TxRangeRootStore` v1 file format + API: `append(start, root)`, `peaks()`, `settledEnd()`,
  `rootWithTail(tail)`, `rebuildPeaksAt(prefixEnd)`.
- I3 `ImmutableDigestCache` v1 format + API.
- I4 `SignerAggregatorClient` additions: `protocolConfiguration(epoch)`, `certificates()`,
  `certificate(hash)`.
- I5 a `BlockSource` record `(blockNo, slot, hash, prevHash, txHashes, rawBlock)` produced by both the
  archive streamer and bean's own stores.

**Then independent agents:**
| WS | Scope | Depends on |
|---|---|---|
| W1 | M0: timers, shadow comparator, counters, latency metric | I1, I4 |
| W2 | M1 CSD: offline mark-vs-`mainnet-csd-658.json` gate (H1) → builder → arm | I1, I4 |
| W3 | M2 CTx: store, tail (fork-safe), beacon from volatile tip, arm | I1, I2, I5 |
| W4 | M3 backfill: download/verify/digest/extract, handovers (M3), OQ-1a fixture (M1) | I2, I3, I5 |
| W5 | M4 digest cache + incremental trio digester + lottery-lost marking (H2) | I3 |
| W6 | Offline vectors → regression tests (CSD 658, CDB 9233, two CTx ranges incl. Byron, 22 messages) | none |
| W7 | M2 parameter-epoch fixes (`protocolConfiguration(epoch)` for lottery and next-params) | I4 |

Sequential only: W3's "full root == real cert" gate needs W4 on a snapshot node (or a from-genesis
preprod node); W5's incremental path needs W4's seed cache on node-1. W6 and W7 can start today.

---

## 8. Evidence produced by this review (`$G/../review-mithril/`)

- `cdn_sample.sh`, `cdn_sample.out` — 94 CDN HEADs; total ≈ 56 GB.
- `koios-byron-blocks-1500000.json`, `koios-byron-block-txs-1500000.json` — Koios, blocks 1500000–1500014.
- `mainnet-proof-byron-fa3343ee0d7c.json`, `proof-byron-decoded.json`, `mainnet-cert-byron-proofanchor.json`
  — aggregator proof + certificate `8c5a78ea…` (bn 14022689).
- `byron_range_check.py`, `byron_range_check.out` — True/True/True; 927,759 non-empty ranges.

Nothing was written to the bean repository or to `$G/data/`.
