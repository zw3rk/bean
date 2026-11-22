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
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * RT2 (release item 3, history truncation). Found on preview on 2026-11-21 (darwin-1, {@code
 * --history-retention 1h --immutable-chunk 1800slots}): about an hour after boot the pruner removed
 * the first stored block above the Mithril snapshot point. From then on every peer that connected
 * was banned ("#78 SEED GAP: chain store's earliest block … does not descend from the seed point"),
 * because the follower folds each new peer's validator from its BOOT seed (the snapshot point) over
 * the stored chain. Within 40 minutes every peer was banned and the node stopped following.
 *
 * <p>The fix seeds new peers from the newest settled nonce checkpoint the node wrote (the state a
 * restart seeds from), and the pruner never goes below that seed.
 */
final class Regression_rt2_pruned_store_seeds_new_peers_from_the_live_checkpoint {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final byte[] BASE_HASH = filled(32, 0xB0); // the unstored snapshot point
  private static final Point SNAPSHOT_POINT = Point.at(1, BASE_HASH);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;
  // One block per 10-slot segment, so the pruner can drop the snapshot's successor alone.
  private static final long[] SLOTS = {5, 15, 25, 35, 45, 55};

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeBytes(prevHash)
            .writeBytes(ISSUER)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, vrf))
            .writeBytes(filled(80, 0x44))
            .writeUInt(1)
            .writeBytes(filled(32, 0xEE))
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
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  private static PraosNonces seedNonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static Supplier<PeerHeaderValidator> factory(
      PraosNonces nonces, long epoch, Map<String, Long> ocert) {
    return () ->
        new PeerHeaderValidator(
            nonces,
            epoch,
            new HashMap<>(ocert),
            -1L,
            Map.<String, PoolDistribution.PoolStake>of(),
            TEN_SLOT_EPOCHS,
            STABILITY_WINDOW,
            (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
            2160);
  }

  /** Our chain above the snapshot point, k=1 so all but the tip settle; returns the tip hash. */
  private static byte[] fill(ChainDb db) {
    byte[] prev = BASE_HASH;
    for (int i = 0; i < SLOTS.length; i++) {
      byte[] ns8 = hdr(i, SLOTS[i], prev, 0x30 + i);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(
              new ChainDb.Block(i, SLOTS[i], h.headerHash(), prev, ns8, new byte[] {0x01})));
      prev = h.headerHash();
    }
    db.awaitSettled();
    return prev;
  }

  /** A peer on our chain: it intersects at our tip, then rolls back to it and ends. */
  private static final class SameChainPeer extends SplitPeerSessionAdapter {
    private final Point tip;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();

    SameChainPeer(Point tip) {
      this.tip = tip;
      script.add(new ChainSyncMessage.RollBackward(tip, new Tip(tip, SLOTS.length - 1)));
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(tip, new Tip(tip, SLOTS.length - 1));
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static MultiPeerFollower follower(ChainDb db, SameChainPeer peer) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        factory(seedNonces(), 0L, Map.of()), // the boot seed: the snapshot's state
        8,
        address -> peer,
        SNAPSHOT_POINT,
        0L);
  }

  /** The live seed the boot wires: the checkpointer's last checkpoint and a factory from it. */
  private static Supplier<Optional<MultiPeerFollower.ValidatorSeed>> liveSeed(
      SettledNonceCheckpointer checkpointer) {
    return () ->
        checkpointer
            .latestCheckpoint()
            .map(
                c ->
                    new MultiPeerFollower.ValidatorSeed(
                        Point.at(c.slot(), c.hash()),
                        factory(c.nonces(), c.epoch(), c.opcertCounters())));
  }

  private static SettledNonceCheckpointer checkpointer(Path dir) {
    return new SettledNonceCheckpointer(
        seedNonces(),
        0L,
        new HashMap<>(),
        BASE_HASH,
        Long.MIN_VALUE,
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        dir.resolve("praos-nonce"));
  }

  private static ChainDb chainDb(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable"), new SealPolicy(Long.MAX_VALUE, 10, 0)), 1);
  }

  @Test
  @Timeout(20)
  void aPeerConnectingAfterThePruneIsSeededFromTheLiveCheckpointNotBanned(@TempDir Path dir) {
    try (ChainDb db = chainDb(dir)) {
      Point tip = Point.at(SLOTS[SLOTS.length - 1], fill(db));
      SettledNonceCheckpointer checkpointer = checkpointer(dir);
      checkpointer.advance(db);
      PraosNonceCheckpoint written = checkpointer.latestCheckpoint().orElseThrow();
      assertEquals(45L, written.slot(), "the checkpoint names the settled tip");
      assertEquals(
          Optional.of(written.slot()),
          PraosNonceCheckpoint.readFrom(dir.resolve("praos-nonce")).map(PraosNonceCheckpoint::slot),
          "the live seed is the checkpoint on disk, the one a restart would seed from");

      SameChainPeer peer = new SameChainPeer(tip);
      MultiPeerFollower f = follower(db, peer);
      f.setLiveValidatorSeed(liveSeed(checkpointer));
      assertEquals(45L, f.validatorSeedFloorSlot(), "the pruner floor is the live seed");

      // The retention horizon would remove everything below slot 50; the floor caps it at 45.
      long removed = db.pruneBelow(Math.min(50L, f.validatorSeedFloorSlot()));
      assertEquals(4L, removed, "the blocks at slots 5..35 are pruned");
      assertEquals(45L, db.firstSlot().orElseThrow(), "the live seed block itself is kept");

      f.runPeer("peerA", () -> !peer.exhausted());
      assertFalse(
          f.registry().isBanned("peerA"),
          "a same-chain peer that connects after the prune is seeded from the live checkpoint");
      assertArrayEquals(
          written.hash(),
          f.seedFor(tip.hash()).point().hash(),
          "the tip anchor uses the live seed");
    }
  }

  @Test
  @Timeout(20)
  void withoutALiveSeedTheBootSeedHoldsTheFloorAtTheSnapshotPoint(@TempDir Path dir) {
    try (ChainDb db = chainDb(dir)) {
      Point tip = Point.at(SLOTS[SLOTS.length - 1], fill(db));
      SameChainPeer peer = new SameChainPeer(tip);
      MultiPeerFollower f = follower(db, peer);
      assertEquals(
          SNAPSHOT_POINT.slotNo(),
          f.validatorSeedFloorSlot(),
          "the boot seed's successor must stay: the floor is the snapshot point");
      assertEquals(0L, db.pruneBelow(Math.min(50L, f.validatorSeedFloorSlot())));
      f.runPeer("peerA", () -> !peer.exhausted());
      assertFalse(f.registry().isBanned("peerA"), "the unpruned boot seed still seeds the peer");
    }
  }

  @Test
  @Timeout(20)
  void theUnfixedPruneStrandsTheBootSeedAndBansThePeer(@TempDir Path dir) {
    // The defect as it ran on preview: the pruner was not floored at the seed, and no live seed
    // existed, so the boot seed's successor was pruned and the next peer was banned.
    try (ChainDb db = chainDb(dir)) {
      Point tip = Point.at(SLOTS[SLOTS.length - 1], fill(db));
      SameChainPeer peer = new SameChainPeer(tip);
      MultiPeerFollower f = follower(db, peer);
      db.pruneBelow(50L);
      f.runPeer("peerA", () -> !peer.exhausted());
      assertTrue(
          f.registry().isBanned("peerA"),
          "without the live seed a pruned store cannot seed the peer (#78 SEED GAP)");
    }
  }

  @Test
  @Timeout(20)
  void anAnchorAtTheSeedOrBelowItPicksTheRightSeed(@TempDir Path dir) {
    try (ChainDb db = chainDb(dir)) {
      Point tip = Point.at(SLOTS[SLOTS.length - 1], fill(db));
      SettledNonceCheckpointer checkpointer = checkpointer(dir);
      checkpointer.advance(db);
      PraosNonceCheckpoint written = checkpointer.latestCheckpoint().orElseThrow();
      MultiPeerFollower f = follower(db, new SameChainPeer(tip));
      f.setLiveValidatorSeed(liveSeed(checkpointer));
      assertArrayEquals(
          written.hash(),
          f.seedFor(written.hash()).point().hash(),
          "an anchor at the seed block is the seed itself");
      byte[] below = db.next(null).orElseThrow().hash(); // slot 5, below the seed at 45
      assertEquals(
          SNAPSHOT_POINT.slotNo(),
          f.seedFor(below).point().slotNo(),
          "an anchor below the live seed keeps the boot seed");
    }
  }

  @Test
  void theLiveSeedIsOfferedInSlotOrder() {
    List<Point> offered =
        new java.util.ArrayList<>(
            List.of(
                Point.at(500, filled(32, 1)),
                Point.at(400, filled(32, 2)),
                Point.at(100, filled(32, 3))));
    MultiPeerFollower.insertBySlotDescending(offered, Point.at(300, filled(32, 4)));
    assertEquals(
        List.of(500L, 400L, 300L, 100L),
        offered.stream().map(Point::slotNo).toList(),
        "the peer answers with the first point it holds, so the seed goes before older points");
    MultiPeerFollower.insertBySlotDescending(offered, Point.at(50, filled(32, 5)));
    assertEquals(50L, offered.get(offered.size() - 1).slotNo(), "an older seed goes last");
  }

  @Test
  void aMultiPeerNodePrunesNothingUntilTheFollowerPublishesItsFloor() {
    assertEquals(0L, LocalServicesStage.initialFollowSeedFloor(true).getAsLong());
    assertEquals(Long.MAX_VALUE, LocalServicesStage.initialFollowSeedFloor(false).getAsLong());
    assertEquals(
        0L,
        FollowStage.followSeedFloor(new java.util.concurrent.atomic.AtomicReference<>())
            .getAsLong(),
        "no follower yet: nothing may be pruned");
  }
}
