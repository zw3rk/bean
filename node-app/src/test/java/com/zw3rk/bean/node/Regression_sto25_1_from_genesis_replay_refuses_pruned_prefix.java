/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO25-1: a front-pruned store must not be folded onto genesis CertState. When history retention
 * (or a snapshot bootstrap) has removed the genesis prefix, the oldest block the {@link ChainDb}
 * holds has {@code blockNo > 0} and {@link ChainDb#holdsGenesis()} is {@code false}. Folding that
 * surviving tail suffix onto the empty genesis seed silently builds a CertState / GovernanceState
 * that reflects only the tail — pool registrations, delegations and DRep votes from the pruned
 * prefix are dropped without a word, while the boot log claims the state reflects full history. The
 * replay must refuse the unanchored fold (return {@code 0L}, genesis seed untouched); a store that
 * still holds block 0 folds normally.
 */
final class Regression_sto25_1_from_genesis_replay_refuses_pruned_prefix {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] } —
   * delegation.
   */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeBytes(poolId)
        .toByteArray();
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certs [ (3, op, vrf, …) ] } — pool registration.
   */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(poolId) // operator (pool key hash)
        .writeBytes(vrf) // vrf key hash
        .writeUInt(0) // pledge
        .writeUInt(170_000_000L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1) // margin = 0/1
        .writeBytes(filled(29, 0xE0)) // reward_account
        .writeArrayHeader(0) // pool_owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool_metadata
        .toByteArray();
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake = {@code stakeByte}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [ {0: addr, 1: coin} ], 2: fee } — one ada-only output. */
  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs (empty)
        .writeUInt(1)
        .writeArrayHeader(1) // outputs
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L) // fee
        .toByteArray();
  }

  /** A body with no certificates (a "tip" block the resuming follow would re-apply). */
  private static byte[] plainBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /**
   * A Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw tx bodies: a
   * 10-field Praos {@code header_body} plus the four Conway body segments and two Leios {@code
   * StrictMaybe} (null) cert segments (mirrors {@code FromGenesisCertStateReplayTest}).
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }

  private static ChainDb open(Path dir) {
    // k large enough that the synthetic blocks stay volatile; the replay spans both stores anyway.
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  /**
   * Add a block whose stored {@code body} is the bare Dijkstra raw block (exactly what the follow
   * stores and feeds {@code applyBlock}); the storage hash/prevHash chain the blocks for linking.
   */
  private static void addStored(ChainDb db, long blockNo, byte[] body) {
    byte[] hash = Blake2b.hash256(body); // a deterministic per-body link hash
    Optional<StoredBlock> tip = db.tip();
    byte[] prev = tip.map(StoredBlock::hash).orElse(new byte[0]);
    long slot = 100L * (blockNo + 1); // strictly increasing, matches the internal block slots
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void minus_prunedPrefixRefusesTheSuffixFold(@TempDir Path dir) {
    // (−) The store no longer holds the genesis prefix (history retention pruned it, or the node
    // bootstrapped from a snapshot): the oldest retained block is block 5, which carries a pool
    // registration, funding and delegation — certs the replay must NOT fold onto the genesis
    // seed. Pre-fix the suffix folded silently (3 blocks, pool registered, σ credited) while the
    // boot log claimed the state reflects full history.
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55); // the stake credential embedded in baseAddress(0x55)
    try (ChainDb db = open(dir)) {
      addStored(
          db,
          5,
          dijkstraBlock(
              600L,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)), // register P (VRF-electable)
              bodyWithOutput(baseAddress(0x55), 100L), // fund cred C with 100
              delegationBody(cred, poolId))); // delegate C → P
      addStored(db, 6, dijkstraBlock(700L, filled(32, 0xC0), plainBody())); // a later "tip" block

      // The observable post-prune state: genesis is gone, the earliest block is past block 0.
      assertFalse(db.holdsGenesis(), "the pruned store must not hold genesis");
      assertEquals(
          5L,
          db.next(null).orElseThrow().blockNo(),
          "the earliest retained block must be past block 0");

      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker);

      assertEquals(
          0L, folded, "a store without the genesis prefix folds nothing onto the genesis seed");
      assertFalse(
          tracker.isPoolRegistered(poolHex),
          "the tail-only pool registration must not enter the genesis-seeded CertState");
      assertEquals(
          0L,
          tracker.liveDelegatedStake(poolHex),
          "the tail-only funding+delegation must not credit σ on the genesis seed");
      assertEquals(
          Optional.empty(),
          tracker.ledgerState().delegatedPool(Credential.keyHash(cred)),
          "no delegation may be recorded from the refused suffix");
    }
  }

  /**
   * C5-PP review-3 F1: on a front-pruned store the from-genesis re-fold folds nothing, so it
   * re-derives no boundary. (−) The boot must not forget a restored PPARAMS-UNKNOWN mark, and it
   * marks the parameters unknown from epoch 0 (they never followed an enactment since genesis).
   * (+) A store that holds block 0 is re-folded completely: the marks are forgotten, none is set.
   */
  @Test
  void minus_aFrontPrunedStoreKeepsTheMarksAndIsMarkedFromEpochZero(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      addStored(db, 5, dijkstraBlock(600L, filled(32, 0xC0), plainBody()));
      addStored(db, 6, dijkstraBlock(700L, filled(32, 0xC0), plainBody()));
      long folded = FromGenesisCertStateReplay.rebuild(db, new LedgerStateTracker());
      assertEquals(0L, folded, "fixture: the pruned store is refused");

      BlockValidator v =
          new BlockValidator(
              new java.util.HashMap<>(),
              new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0),
              0,
              true);
      v.markProtocolParamsUncertain(7, "restored: a skip on an earlier run");
      StorageStage.forgetRederivedPparamsMarks(
          v, null, null, null, FromGenesisCertStateReplay.holdsFromGenesis(db));
      assertTrue(
          v.protocolParamsUncertainty(7).contains("restored"), "nothing re-derived: kept");

      LedgerStage.markIncompleteRefold(v, LedgerStage.refoldRan(true, 2, folded));
      assertTrue(
          v.protocolParamsUncertainty(0).contains("did not fold the stored chain from block 0"),
          "unknown from epoch 0");
    }
  }

  @Test
  void plus_aGenesisHoldingStoreIsRefoldedAndItsMarksForgotten(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      addStored(db, 0, dijkstraBlock(100L, filled(32, 0xC0), plainBody()));
      addStored(db, 1, dijkstraBlock(200L, filled(32, 0xC0), plainBody()));
      long folded = FromGenesisCertStateReplay.rebuild(db, new LedgerStateTracker());

      BlockValidator v =
          new BlockValidator(
              new java.util.HashMap<>(),
              new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0),
              0,
              true);
      v.markProtocolParamsUncertain(7, "restored: a skip on an earlier run");
      StorageStage.forgetRederivedPparamsMarks(
          v, null, null, null, FromGenesisCertStateReplay.holdsFromGenesis(db));
      LedgerStage.markIncompleteRefold(v, LedgerStage.refoldRan(true, 2, folded));
      assertEquals(null, v.protocolParamsUncertainty(7), "re-derived by the complete re-fold");
      assertEquals(null, v.protocolParamsUncertainty(0));
    }
  }

  @Test
  void plus_genesisHoldingStoreFoldsFromBlockZero(@TempDir Path dir) {
    // (+) The store holds genesis from block 0: the replay folds from block 0 through the tip
    // and returns the replayed block count, rebuilding the historical registration/delegation.
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55);
    try (ChainDb db = open(dir)) {
      addStored(
          db,
          0,
          dijkstraBlock(
              100L,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)),
              bodyWithOutput(baseAddress(0x55), 100L),
              delegationBody(cred, poolId)));
      addStored(db, 1, dijkstraBlock(200L, filled(32, 0xC0), plainBody()));

      assertTrue(db.holdsGenesis(), "the intact store must hold genesis");

      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker);

      assertEquals(2L, folded, "both local blocks must be folded into the tracker");
      assertTrue(
          tracker.isPoolRegistered(poolHex), "the historical pool registration must be rebuilt");
      assertEquals(
          Optional.of(poolHex),
          tracker.ledgerState().delegatedPool(Credential.keyHash(cred)),
          "the historical delegation must be rebuilt");
      assertEquals(
          100L,
          tracker.liveDelegatedStake(poolHex),
          "the funded+delegated stake must reflect the replayed history");
    }
  }
}
