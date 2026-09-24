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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>P4a — the from-genesis seed must be a state-consistent SETTLED checkpoint</b> ({@code
 * lode/plan/leios-fork-recovery.md}; evidence {@code lode/research/leios/eb-park-cascade.md}
 * §"Defect 1 — the fork trap").
 *
 * <p>On the snapshot-less from-genesis path the per-peer validator seed was assembled from three
 * independent reads — η and the epoch from the live fold engine, the <em>point</em> from {@code
 * chainDb.tip()} — with an <b>empty</b> op-cert baseline, and that point is the <b>volatile,
 * rollback-able, possibly self-forged</b> tip. Two consequences:
 *
 * <ul>
 *   <li>{@code PeerHeaderValidator.fastForwardThrough} assumes its state corresponds <em>exactly</em>
 *       to its seed point, so pairing tip-state with any other point replays already-accounted
 *       headers — especially across an epoch boundary, where the boundary nonce is folded twice;
 *   <li>{@code MultiPeerFollower} refuses (and bans) any peer whose intersection is below that
 *       volatile seed, so an ordinary ≤ k fork becomes a terminal wedge.
 * </ul>
 *
 * <p>The required object is a <b>checkpoint</b> — point + Praos nonce state + epoch + op-cert state
 * <em>at that exact point</em> — anchored at the {@code settled} tip, which is never rolled back.
 * {@link PraosNonceCheckpoint} already <em>is</em> that object and {@link SettledNonceCheckpointer}
 * already builds one; from genesis there is simply no seed point below the earliest stored block,
 * which is what this pins.
 *
 * <p>Synthetic ground truth, no oracle: a real {@link ChainDb} of real CBOR Conway headers over a
 * 10-slot epoch schedule, crossing <b>two</b> epoch boundaries, compared against a contiguous fold
 * through the same {@link PeerHeaderValidator} the follow path uses.
 */
final class Regression_from_genesis_seed_settled_checkpoint {

  private static final byte[] ISSUER_A = filled(32, 0xA0);
  private static final byte[] ISSUER_B = filled(32, 0xA1);
  /** Block 0's prev-hash. From genesis there is NO seed point below it. */
  private static final byte[] GENESIS_PREV = filled(32, 0x00);

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;
  private static final long[] SLOTS = {5, 7, 8, 15, 17, 25, 27}; // boundaries at 10 and 20

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer,
      long ocertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(issuer)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(filled(32, 0xEE))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(ocertCounter)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf, byte[] issuer,
      long ocertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf, issuer, ocertCounter))
        .toByteArray();
  }

  /** A genesis-rooted Conway chain with two issuers and rising op-cert counters. */
  private static List<byte[]> fillFromGenesis(ChainDb db) {
    List<byte[]> ns8s = new ArrayList<>();
    byte[] prev = GENESIS_PREV;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] issuer = (i % 2 == 0) ? ISSUER_A : ISSUER_B;
      byte[] ns8 = hdr(i, SLOTS[i], prev, 0x30 + i, issuer, i / 2);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})),
          "block " + i + " appended");
      ns8s.add(ns8);
      prev = h.headerHash();
    }
    db.awaitSettled();
    return ns8s;
  }

  /** The genesis Praos nonce state (η₀ in every slot — the from-genesis producer's seed). */
  private static PraosNonces genesisNonces() {
    Nonce eta0 = new Nonce(filled(32, 0x01));
    return new PraosNonces(eta0, eta0, eta0, eta0, eta0);
  }

  /** The fold engine the follow path uses, seeded at genesis (accept-all crypto). */
  private static PeerHeaderValidator genesisFolder() {
    return new PeerHeaderValidator(
        genesisNonces(),
        0L,
        new HashMap<>(),
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
        2160);
  }

  @Test
  void aFromGenesisNodeCanCheckpointItsSettledTipStateConsistently(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> ns8s = fillFromGenesis(db);
      Path file = dir.resolve("praos-nonce");

      // From genesis there is no seed point below block 0 — the checkpointer must fold the settled
      // chain from η₀ anyway and write a checkpoint at the settled tip.
      SettledNonceCheckpointer checkpointer =
          SettledNonceCheckpointer.fromGenesis(
              genesisNonces(), TEN_SLOT_EPOCHS, STABILITY_WINDOW, file);
      checkpointer.advance(db);

      PraosNonceCheckpoint written =
          PraosNonceCheckpoint.readFrom(file)
              .orElseThrow(
                  () ->
                      new AssertionError(
                          "a from-genesis node must be able to build a SETTLED checkpoint — without"
                              + " one its per-peer validators are seeded at the volatile tip"));

      long settledTipSlot = db.settledTip().orElseThrow().slotNo();
      int settledCount = 0;
      for (long s : SLOTS) {
        if (s <= settledTipSlot) {
          settledCount++;
        }
      }

      // Ground truth: a contiguous fold of exactly the settled headers from genesis.
      PeerHeaderValidator reference = genesisFolder();
      List<BlockHeader> settledHeaders = new ArrayList<>();
      for (int i = 0; i < settledCount; i++) {
        settledHeaders.add(BlockHeader.decode(ns8s.get(i)));
      }
      reference.fastForwardThrough(settledHeaders);

      assertEquals(settledTipSlot, written.slot(), "the checkpoint is AT the settled tip");
      assertArrayEquals(
          db.settledTip().orElseThrow().hash(), written.hash(), "…and names that exact block");
      assertArrayEquals(
          reference.epochNonce(),
          written.nonces().epoch().value(),
          "η at the checkpoint equals a contiguous genesis→settled-tip fold");
      assertEquals(reference.currentEpoch(), written.epoch(), "…and so does the epoch");
      assertTrue(written.epoch() >= 2, "the chain crosses two epoch boundaries");
      assertEquals(
          reference.opcertCountersSnapshot(),
          written.opcertCounters(),
          "the op-cert baseline is carried too — the from-genesis seed used an EMPTY map");
      assertFalse(written.opcertCounters().isEmpty(), "both issuers are represented");
    }
  }

  @Test
  void seedingFromTheSettledCheckpointEqualsAFullGenesisFold(@TempDir Path dir) {
    // The state/point pairing invariant: a validator seeded from the checkpoint and fast-forwarded
    // over the REMAINING (volatile) headers must land on exactly the state a single genesis→tip
    // fold produces. Pairing tip-state with an older point instead replays already-accounted
    // headers — the eta corruption rev 1's "one-line settledTip swap" would have caused.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      List<byte[]> ns8s = fillFromGenesis(db);
      Path file = dir.resolve("praos-nonce");
      SettledNonceCheckpointer.fromGenesis(genesisNonces(), TEN_SLOT_EPOCHS, STABILITY_WINDOW, file)
          .advance(db);
      PraosNonceCheckpoint ck =
          PraosNonceCheckpoint.readFrom(file).orElseThrow(() -> new AssertionError("no checkpoint"));

      // Resume: seed at the checkpoint, fold only what is above it.
      PeerHeaderValidator resumed =
          new PeerHeaderValidator(
              ck.nonces(),
              ck.epoch(),
              new HashMap<>(ck.opcertCounters()),
              -1L,
              Map.<String, PoolDistribution.PoolStake>of(),
              TEN_SLOT_EPOCHS,
              STABILITY_WINDOW,
              (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
              2160);
      List<BlockHeader> above = new ArrayList<>();
      for (byte[] ns8 : ns8s) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() > ck.slot()) {
          above.add(h);
        }
      }
      assertFalse(above.isEmpty(), "the volatile window is non-empty (k=1)");
      resumed.fastForwardThrough(above);

      PeerHeaderValidator full = genesisFolder();
      List<BlockHeader> all = new ArrayList<>();
      for (byte[] ns8 : ns8s) {
        all.add(BlockHeader.decode(ns8));
      }
      full.fastForwardThrough(all);

      assertArrayEquals(
          full.epochNonce(),
          resumed.epochNonce(),
          "η after the checkpoint resume equals the single genesis→tip fold, across the epoch"
              + " boundaries in between");
      assertArrayEquals(full.nextEpochNonce(), resumed.nextEpochNonce(), "…and the next-epoch η");
      assertEquals(full.currentEpoch(), resumed.currentEpoch());
      assertEquals(
          full.opcertCountersSnapshot(),
          resumed.opcertCountersSnapshot(),
          "…and the op-cert counters — no issuer's baseline is lost or double-counted");
    }
  }
}
