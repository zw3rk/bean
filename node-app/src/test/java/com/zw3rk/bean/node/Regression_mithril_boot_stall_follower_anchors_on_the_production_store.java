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

import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mithril boot stall (2026-11-18), the M3 half, through the PRODUCTION store. The M3 tests build
 * the store with the four-argument constructor, which always keeps the snapshot parent
 * (MultiPeerFollowerTest#stillBootstrapsFromTheOfferedSnapshotStart). The node opens it through
 * {@link FullNodeMain#openChainDb}, whose default posture (exact chain-extension admission off)
 * used to drop the parent; the empty store then could not position the snapshot point and every
 * peer was refused as a hash-only anchor. Upstream checks the first header against the snapshot's
 * annotated tip (ouroboros-consensus 0ce94ef21: HeaderValidation.hs:186, :368-380).
 */
final class Regression_mithril_boot_stall_follower_anchors_on_the_production_store {

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final long SNAPSHOT_BLOCK = 99;
  private static final long SNAPSHOT_SLOT = 100;

  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages) {
      this.intersect = intersect;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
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

  /** (+) RED before the fix: refused as hash-only. GREEN: a fragment off the snapshot point. */
  @Test
  @Timeout(15)
  void aFreshProductionStoreAnchorsTheFirstPeerOnTheSnapshotPoint(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = filled(0x21);
    Point snapshot = Point.at(SNAPSHOT_SLOT, snapshotHash);
    long best;
    long before = MultiPeerFollower.hashOnlyAnchorRefusals();
    try (ChainDb db = productionStore(dir, snapshotHash)) {
      ScriptedPeer peer = peerFrom(snapshot, hdr(SNAPSHOT_BLOCK + 1, 101, snapshotHash, 0x4A));
      best = runAndSample(follower(db, peer, snapshot), "peerA", peer);
    }
    assertEquals(
        before, MultiPeerFollower.hashOnlyAnchorRefusals(), "the snapshot point is positioned");
    assertEquals(SNAPSHOT_BLOCK + 1, best, "the first block after the snapshot competes");
  }

  /** (−) the position is enforced, not waved through: an inflated first block number is refused. */
  @Test
  @Timeout(15)
  void theSnapshotPositionStillRefusesAnInflatedFirstBlockNumber(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = filled(0x21);
    Point snapshot = Point.at(SNAPSHOT_SLOT, snapshotHash);
    long best;
    try (ChainDb db = productionStore(dir, snapshotHash)) {
      ScriptedPeer peer = peerFrom(snapshot, hdr(999, 101, snapshotHash, 0x4A));
      best = runAndSample(follower(db, peer, snapshot), "peerA", peer);
    }
    assertTrue(best < 999, "block 999 off snapshot block 99 is not an extension: " + best);
  }

  /** The store exactly as the node opens it, on the shipped default posture. */
  private static ChainDb productionStore(Path dir, byte[] snapshotHash) throws Exception {
    Path state =
        Files.write(dir.resolve("state"), headerState(SNAPSHOT_BLOCK, SNAPSHOT_SLOT, snapshotHash));
    SnapshotBundleLoader.Bundle bundle = NodeBootstrap.loadSnapshotBundle(state, null, true);
    ChainDb db =
        FullNodeMain.openChainDb(
            dir,
            null,
            NetworkTarget.resolve("preview"),
            bundle,
            false, // -Dcardano.bean.chain-extension.enforce is OFF by default
            ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    assertTrue(db.tip().isEmpty(), "a fresh store");
    assertTrue(!db.enforcesExactChainExtensions(), "the shipped default posture");
    return db;
  }

  private static ScriptedPeer peerFrom(Point snapshot, byte[] firstHeader) {
    return new ScriptedPeer(
        snapshot,
        List.of(
            new ChainSyncMessage.RollBackward(snapshot, ANY_TIP),
            new ChainSyncMessage.RollForward(firstHeader, ANY_TIP),
            new ChainSyncMessage.AwaitReply()));
  }

  private static MultiPeerFollower follower(ChainDb db, ScriptedPeer peer, Point fallbackStart) {
    Map<String, MultiPeerFollower.PeerSession> peers = new HashMap<>();
    peers.put("peerA", peer);
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(true),
        8,
        peers::get,
        fallbackStart,
        0L);
  }

  private static long runAndSample(MultiPeerFollower f, String peerName, ScriptedPeer peer) {
    long[] best = {-1};
    f.runPeer(
        peerName,
        () -> {
          var view = f.registry().candidateTips().get(peerName);
          if (view != null) {
            best[0] = Math.max(best[0], view.blockNo());
          }
          return !peer.exhausted();
        });
    return best[0];
  }

  /** The snapshot {@code [version, [ledgerState, headerState]]} with only the AnnTip filled in. */
  private static byte[] headerState(long blockNo, long slot, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(blockNo)
        .toByteArray();
  }

  private static byte[] filled(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
