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
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #117: the from-genesis CertState rebuild. On a from-genesis node the staking-ledger tracker is
 * seeded at GENESIS, but the durable UTxO overlay makes the live follow RESUME FROM THE TIP — so
 * the tracker (a follow {@code BlockSink}) never folds the historical pool-registration /
 * delegation certs and every pool reads {@code registered=false} / σ=0. {@link
 * FromGenesisCertStateReplay} replays the local durable chain (the {@link ChainDb}) through the
 * tracker on boot, rebuilding the cert/stake state the resuming follow would miss. These tests
 * drive the rebuild over a synthetic ChainDb of Dijkstra (arm-8) blocks.
 */
final class FromGenesisCertStateReplayTest {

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
   * StrictMaybe} (null) cert segments (mirrors {@code LedgerStateTrackerTest#dijkstraBlock}).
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
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    long slot = 100L * (blockNo + 1); // strictly increasing, matches the internal block slots
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void replaysHistoricalPoolRegistrationAndDelegation(@TempDir Path dir) {
    // POSITIVE: a from-genesis chain whose ONLY pool-registration + delegation lives in block 0
    // (the
    // historical block the resuming follow, starting from the tip, would never fold). The boot
    // replay rebuilds it: the pool reads registered=true and its delegated σ reflects the funded
    // UTxO stake — the state a from-genesis producer needs to be VRF-elected.
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55); // the stake credential embedded in baseAddress(0x55)
    try (ChainDb db = open(dir)) {
      addStored(
          db,
          0,
          dijkstraBlock(
              100L,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)), // register P (VRF-electable)
              bodyWithOutput(baseAddress(0x55), 100L), // fund cred C with 100
              delegationBody(cred, poolId))); // delegate C → P
      addStored(db, 1, dijkstraBlock(200L, filled(32, 0xC0), plainBody())); // a later "tip" block

      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker);

      assertEquals(2L, folded, "both local blocks must be folded into the tracker");
      assertTrue(
          tracker.isPoolRegistered(poolHex),
          "the historical pool-registration cert must be rebuilt — the pool reads registered=true");
      assertEquals(
          Optional.of(poolHex),
          tracker.ledgerState().delegatedPool(Credential.keyHash(cred)),
          "the historical delegation must be rebuilt");
      assertEquals(
          100L,
          tracker.liveDelegatedStake(poolHex),
          "the funded+delegated UTxO stake (σ numerator) must reflect the replayed history");
    }
  }

  @Test
  void ebCarriedDelegationIsCreditedByTheEbAwareReplay(@TempDir Path dir) {
    // #193 (RCA #189): on a Linear-Leios net the stake_delegation cert lands in an ENDORSER BLOCK,
    // not the ranking block. The RB registers the pool + funds the delegator; the delegation lives
    // only in the EB. The 2-arg RB-only replay therefore DROPS it (σ=0 — the bug), while the 3-arg
    // EB-aware overload — fed the EB tx bodies keyed by the RB's slot (what EbTxStore persists) —
    // credits it. This is the replay-level seam; Regression_193 pins the full persist-and-restart.
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = filled(28, 0x55);
    byte[] delegation = delegationBody(cred, poolId); // the EB-carried cert
    try (ChainDb db = open(dir)) {
      // block 0 (stored slot 100): register P + fund C in the RANKING block — no delegation here.
      addStored(
          db,
          0,
          dijkstraBlock(
              100L,
              filled(32, 0xC0),
              poolRegBody(poolId, filled(32, 0x01)),
              bodyWithOutput(baseAddress(0x55), 100L)));
      // WP7 (cert-gated): the delegation enters the state only via an ANNOUNCING RB (slot 200)
      // whose direct child CERTIFIES (slot 300) — the EB source is keyed by the announcer's slot.
      var announcer =
          SyntheticLeiosBlocks.v2Block(
              1,
              200L,
              db.tip().orElseThrow().hash(),
              SyntheticLeiosBlocks.announcement(new byte[32], 1082),
              false,
              null,
              List.of());
      db.addBlock(
          new ChainDb.Block(
              1,
              200L,
              announcer.headerHash(),
              db.tip().orElseThrow().hash(),
              new byte[] {1},
              announcer.block()));
      var certRb =
          SyntheticLeiosBlocks.v2Block(
              2,
              300L,
              announcer.headerHash(),
              null,
              true,
              SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      db.addBlock(
          new ChainDb.Block(
              2,
              300L,
              certRb.headerHash(),
              announcer.headerHash(),
              new byte[] {2},
              certRb.block()));

      // RB-only (2-arg): the delegation is invisible — the #189 drop.
      LedgerStateTracker rbOnly = new LedgerStateTracker();
      // CN26 (OWNER 2026-12-06): the cert block certifies an EB this replay cannot resolve, so it
      // is HELD, not applied body-only: the replay stops there (state is what the RB before it
      // left).
      org.junit.jupiter.api.Assertions.assertThrows(
          com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
          () -> FromGenesisCertStateReplay.rebuild(db, rbOnly));
      assertTrue(rbOnly.isPoolRegistered(poolHex), "the RB-carried pool-reg is folded either way");
      assertEquals(
          0L, rbOnly.liveDelegatedStake(poolHex), "RB-only replay drops the EB-carried delegation");

      // EB-aware (3-arg): the announced EB's delegation folds at the CERT block (WP7).
      LedgerStateTracker ebAware = new LedgerStateTracker();
      FromGenesisCertStateReplay.rebuild(
          db,
          ebAware,
          (slot, ebHash) -> slot == 200L ? Optional.of(List.of(delegation)) : Optional.empty());
      assertEquals(
          Optional.of(poolHex),
          ebAware.ledgerState().delegatedPool(Credential.keyHash(cred)),
          "the EB-aware replay rebuilds the EB-carried delegation");
      assertEquals(
          100L,
          ebAware.liveDelegatedStake(poolHex),
          "the funded+delegated stake (σ numerator) reflects the EB-carried delegation");
    }
  }

  @Test
  void emptyChainFoldsNothing(@TempDir Path dir) {
    // NEGATIVE: a cold from-genesis boot (an empty local store) folds nothing — the live follow
    // then
    // builds the state forward from origin, exactly as before. No pool is conjured into existence.
    try (ChainDb db = open(dir)) {
      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker);
      assertEquals(0L, folded, "an empty store yields no folded blocks");
      assertFalse(
          tracker.isPoolRegistered(HEX.formatHex(filled(28, 0xAA))),
          "no pool is registered from an empty chain");
    }
  }

  @Test
  void genesisOnlyCertlessChainRegistersNoPool(@TempDir Path dir) {
    // NEGATIVE: a genesis-only chain that carries no stake certs folds its block(s) but registers
    // no
    // pool beyond what genesis seeded — the rebuild folds history, it does not invent
    // registrations.
    try (ChainDb db = open(dir)) {
      addStored(db, 0, dijkstraBlock(100L, filled(32, 0xC0), plainBody()));
      LedgerStateTracker tracker = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, tracker);
      assertEquals(1L, folded, "the certless genesis block is folded");
      assertFalse(
          tracker.isPoolRegistered(HEX.formatHex(filled(28, 0xAA))),
          "a certless chain registers no pool");
    }
  }

  /** A sink folding into {@code tracker}, throwing at {@code failSlot} (-1: never). */
  private static com.zw3rk.bean.consensus.runtime.BlockSink failingAt(
      LedgerStateTracker tracker, long failSlot) {
    return new com.zw3rk.bean.consensus.runtime.BlockSink() {
      @Override
      public void applyBlock(
          com.zw3rk.bean.ledger.conway.LedgerPoint point, byte[] rawBlock) {
        if (point.slot() == failSlot) {
          throw new IllegalStateException("AD13: un-foldable historical record");
        }
        tracker.applyBlock(point, rawBlock);
      }

      @Override
      public void rollbackTo(com.zw3rk.bean.ledger.conway.LedgerPoint point) {
        tracker.rollbackTo(point);
      }
    };
  }

  /**
   * AD13 (-): one un-foldable record must not escape {@code rebuildThrough} (it used to wedge the
   * whole boot); the walk stops at the last good block, counts the stop, and returns the folded
   * count so the caller can see the walk is partial.
   */
  @Test
  void ad13AFailingRecordStopsTheWalkInsteadOfThrowing(@TempDir Path dir) {
    byte[] poolId = filled(28, 0xAA);
    try (ChainDb db = open(dir)) {
      addStored(
          db, 0, dijkstraBlock(100L, filled(32, 0xC0), poolRegBody(poolId, filled(32, 0x01))));
      addStored(db, 1, dijkstraBlock(200L, filled(32, 0xC0), plainBody()));
      addStored(db, 2, dijkstraBlock(300L, filled(32, 0xC0), plainBody()));
      LedgerStateTracker tracker = new LedgerStateTracker();
      long before = FromGenesisCertStateReplay.replayStoppedCount();

      long folded =
          FromGenesisCertStateReplay.rebuildThrough(
              db,
              failingAt(tracker, 200L),
              com.zw3rk.bean.node.EbFoldingBlockSink.ClosureResolver.NONE,
              com.zw3rk.bean.node.EbFoldingBlockSink.ClosureFetcher.NONE);

      assertEquals(1L, folded, "stopped at the last good block");
      assertTrue(tracker.isPoolRegistered(HEX.formatHex(poolId)), "state up to the stop is kept");
      assertEquals(before + 1, FromGenesisCertStateReplay.replayStoppedCount(), "counted");
    }
  }

  /** AD13 (+): without a failing record the walk is complete and counts no stop. */
  @Test
  void ad13AHealthyWalkIsCompleteAndCountsNoStop(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      addStored(db, 0, dijkstraBlock(100L, filled(32, 0xC0), plainBody()));
      addStored(db, 1, dijkstraBlock(200L, filled(32, 0xC0), plainBody()));
      long before = FromGenesisCertStateReplay.replayStoppedCount();
      long folded =
          FromGenesisCertStateReplay.rebuildThrough(
              db,
              failingAt(new LedgerStateTracker(), -1L),
              com.zw3rk.bean.node.EbFoldingBlockSink.ClosureResolver.NONE,
              com.zw3rk.bean.node.EbFoldingBlockSink.ClosureFetcher.NONE);
      assertEquals(2L, folded);
      assertEquals(before, FromGenesisCertStateReplay.replayStoppedCount());
    }
  }
}
