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
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Neon#xhigh CRITICAL-6 regressions for {@link SinglePeerForkReorg} under a non-empty Peras
 * snapshot: equal-weight tiebreak equalizes blockNo before VRF, and the forge-defer snapshot is
 * gated on the buffered branch not being lighter than our boosted chain.
 */
final class SinglePeerForkReorgPerasTest {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(
            prevHash.length == 0
                ? new byte[] {(byte) 0xf6}
                : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  /** Our chain: block0(slot0) -> block1(slot101, vrf oursVrf) -> block2(slot102, vrf oursVrf). */
  private static byte[][] seedOurChain(ChainDb db, RecordingSink sink, int oursVrf) {
    byte[][] hashes = new byte[3][];
    byte[] prev = new byte[0];
    long[] slots = {0L, 101L, 102L};
    int[] vrfs = {0x40, oursVrf, oursVrf};
    for (int n = 0; n <= 2; n++) {
      byte[] ns8 = hdr(n, slots[n], prev, vrfs[n]);
      hashes[n] = hashOf(ns8);
      db.addBlock(toBlock(ns8));
      sink.applyBlock(new LedgerPoint(slots[n], hashes[n]), new byte[] {(byte) n});
      prev = hashes[n];
    }
    return hashes;
  }

  private static ReorgCoordinator.ForkBlock forkOf(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ReorgCoordinator.ForkBlock(
        toBlock(ns8), new LedgerPoint(h.slot(), h.headerHash()), new byte[] {0x01});
  }

  @Test
  void equalWeightTiebreakKeepsOursOnWorseVrfLongerCandidate(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      byte[][] ours = seedOurChain(db, sink, 0x10); // ours tip block2, BETTER vrf
      // Ours boosted +1 on its tip: total 2+1=3. Candidate reaches block3 (total 3), worse VRF.
      AtomicReference<PerasWeightSnapshot> live =
          new AtomicReference<>(PerasWeightSnapshot.EMPTY.add(102L, ours[2], 1L));
      SinglePeerForkReorg follower = new SinglePeerForkReorg(db, sink, false, null, live::get);
      byte[] c1 = hdr(1, 101L, ours[0], 0xFF);
      byte[] c2 = hdr(2, 102L, hashOf(c1), 0xFF);
      byte[] c3 = hdr(3, 103L, hashOf(c2), 0xFF);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, follower.offer(forkOf(c1), BlockHeader.decode(c1)));
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, follower.offer(forkOf(c2), BlockHeader.decode(c2)));
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          follower.offer(forkOf(c3), BlockHeader.decode(c3)),
          "equal total weight: weighted tiebreak keeps ours (better VRF), raw blockNo must not"
              + " win");
      assertTrue(
          Arrays.equals(ours[2], db.tip().orElseThrow().hash()), "tip unchanged: our block2");
    }
  }

  @Test
  void producerDoesNotDeferToLighterBufferedBranchOnHeavierBoostedChain(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      byte[][] ours = seedOurChain(db, sink, 0x10);
      // Ours boosted +10 on tip (relative weight 12); candidate branch reaches block3 (weight 3).
      AtomicReference<PerasWeightSnapshot> live =
          new AtomicReference<>(PerasWeightSnapshot.EMPTY.add(102L, ours[2], 10L));
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true, null, live::get);
      byte[] c1 = hdr(1, 101L, ours[0], 0xFF);
      byte[] c2 = hdr(2, 102L, hashOf(c1), 0xFF);
      byte[] c3 = hdr(3, 103L, hashOf(c2), 0xFF);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, producer.offer(forkOf(c1), BlockHeader.decode(c1)));
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, producer.offer(forkOf(c2), BlockHeader.decode(c2)));
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, producer.offer(forkOf(c3), BlockHeader.decode(c3)));
      assertFalse(
          producer.forgeShouldDeferToNetworkBranch(),
          "buffered branch is lighter than our boosted chain: never suppress the forge");
      assertTrue(Arrays.equals(ours[2], db.tip().orElseThrow().hash()));
    }
  }

  @Test
  void producerStillDefersWhenOursUnboostedDespiteUnrelatedCert(
      @TempDir java.nio.file.Path dir) {
    // Non-blocking follow-up: ourBoost == 0 ⇒ deferral stays armed (the #171 private-fork
    // case) even when the buffered branch is lighter by weight and an UNRELATED cert makes the
    // snapshot non-empty. Gating deferral purely on candTotal >= ourTotal disabled #171
    // whenever any unrelated cert existed.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      byte[][] ours = seedOurChain(db, sink, 0x10); // tip block2, unboosted (total 2)
      AtomicReference<PerasWeightSnapshot> live =
          new AtomicReference<>(
              PerasWeightSnapshot.EMPTY.add(999_999L, filled(32, 0x09), 10L));
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true, null, live::get);
      byte[] c1 = hdr(1, 101L, ours[0], 0xFF); // shorter buffered branch (total 1 < ours 2)
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, producer.offer(forkOf(c1), BlockHeader.decode(c1)));
      assertTrue(
          producer.forgeShouldDeferToNetworkBranch(),
          "ourBoost == 0: #171 deferral armed despite lighter branch + unrelated cert");
      assertTrue(Arrays.equals(ours[2], db.tip().orElseThrow().hash()));
    }
  }
}
