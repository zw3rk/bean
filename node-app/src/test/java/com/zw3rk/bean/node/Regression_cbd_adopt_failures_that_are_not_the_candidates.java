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

import static com.zw3rk.bean.node.AdoptFailureSupport.branch;
import static com.zw3rk.bean.node.AdoptFailureSupport.follower;
import static com.zw3rk.bean.node.AdoptFailureSupport.openDb;
import static com.zw3rk.bean.node.AdoptFailureSupport.register;
import static com.zw3rk.bean.node.AdoptFailureSupport.seedChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.hashOf;
import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorMode;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.leios.LeiosCertRbParkedException;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The exits from an adopt that say nothing about the candidate's block keep today's handling: they
 * are not remembered, no candidate is dropped and no connection is ended by the new code. Upstream
 * records only a ledger validation error as an invalid block; a storage failure shuts the node
 * down, and any other exception in chain selection ends the node ({@code ouroboros-consensus
 * release-ouroboros-consensus-4.2.0.0, Storage/ChainDB/Impl/ChainSel.hs:1313-1344}, {@code
 * Node/RethrowPolicy.hs:55-78}).
 *
 * <p>Also pins the exit this fix introduces: a failure while OUR OWN blocks are put back stays loud
 * and leaves a consistent prefix of our own chain. And the stale-own-fork re-anchor, a second place
 * that applies a candidate's branch, which now ends the supplying connection instead of throwing.
 */
final class Regression_cbd_adopt_failures_that_are_not_the_candidates {

  /** Stands in for a failure the registered classifier calls node-wide (a storage failure). */
  private static final class StorageLikeFailure extends RuntimeException {
    StorageLikeFailure() {
      super("synthetic storage failure");
    }
  }

  /** Recording halter and node-wide classifier for one test; restored on close. */
  private static final class Node implements AutoCloseable {
    final List<Integer> halts = new CopyOnWriteArrayList<>();
    private final NodeFatal.Halter previousHalter = NodeFatal.arm(halts::add);
    private final Predicate<Throwable> previousClassifier;

    Node(boolean classifyStorage) {
      previousClassifier =
          NodeFatal.classifyNodeWide(classifyStorage ? t -> t instanceof StorageLikeFailure : null);
    }

    @Override
    public void close() {
      NodeFatal.arm(previousHalter);
      NodeFatal.classifyNodeWide(previousClassifier);
    }
  }

  private static long failures() {
    return PeerThreadFailures.shared().failures(MultiPeerFollower.BRANCH_ADOPT_ROLE);
  }

  /** A forward extension of two blocks off block 3, registered under "peer". */
  private static final class Fixture {
    final ChainDb db;
    final List<byte[]> ours;
    final List<byte[]> ext;
    final AdoptFailureSupport.Sink sink = new AdoptFailureSupport.Sink();
    final AdoptFailureSupport.FetchSession peer;
    final MultiPeerFollower f;
    final long failuresBefore = failures();

    Fixture(Path dir, int k, int ourTip, int extLen) {
      db = openDb(dir, k);
      ours = seedChain(db, ourTip);
      ext = branch(hashOf(ours.get(ourTip)), ourTip + 1, 100L * ourTip + 10, extLen, 0x42);
      peer = new AdoptFailureSupport.FetchSession(ext);
      f = follower(db, sink, Map.of("peer", peer), 5_000L);
      register(f, "peer", hashOf(ours.get(ourTip)), ext, peer);
    }

    void assertNothingRemembered() {
      assertEquals(0, f.refusedAtAdoptCount(), "nothing is remembered");
      assertTrue(f.registry().candidateTips().containsKey("peer"), "the candidate stays");
      assertTrue(peer.closers.isEmpty(), "no connection is ended");
      assertEquals(failuresBefore, failures(), "no branch-adopt failure is counted");
    }
  }

  @Test
  @Timeout(120)
  void aStorageFailureAtAdoptHaltsAndIsNotRemembered(@TempDir Path dir) {
    try (Node node = new Node(true)) {
      Fixture x = new Fixture(dir, 2160, 3, 2);
      x.sink.failAllApplies = StorageLikeFailure::new;
      try (ChainDb db = x.db) {
        assertTrue(x.f.runSelectionTick(x.f::selectAndMaybeSwitch), "the tick still sees it");
        assertEquals(List.of(NodeFatal.EXIT_CODE), node.halts);
        x.assertNothingRemembered();
      }
    }
  }

  @Test
  @Timeout(120)
  void anErrorAtAdoptHaltsAndIsNotRemembered(@TempDir Path dir) {
    try (Node node = new Node(false)) {
      Fixture x = new Fixture(dir, 2160, 3, 2);
      x.sink.failAllApplies = () -> new StackOverflowError("synthetic");
      try (ChainDb db = x.db) {
        assertThrows(StackOverflowError.class, x.f::selectAndMaybeSwitch);
        assertFalse(node.halts.isEmpty());
        x.assertNothingRemembered();
      }
    }
  }

  @Test
  @Timeout(120)
  void aRefusedChainRollbackStaysLoudAndIsNotRemembered(@TempDir Path dir) {
    try (Node node = new Node(false)) {
      // k = 2 and a four-block extension whose first block fails: the store cannot be rolled back.
      Fixture x = new Fixture(dir, 2, 1, 4);
      x.sink.failApply.put(
          AdoptFailureSupport.hex(hashOf(x.ext.get(0))),
          () -> new IllegalStateException("synthetic"));
      try (ChainDb db = x.db) {
        assertThrows(
            ReorgCoordinator.ChainRollbackRefusedException.class, x.f::selectAndMaybeSwitch);
        x.assertNothingRemembered();
      }
    }
  }

  @Test
  @Timeout(120)
  void aSinkRollbackFailureStaysLoudAndIsNotRemembered(@TempDir Path dir) {
    try (Node node = new Node(false)) {
      Fixture x = new Fixture(dir, 2160, 3, 2);
      x.sink.failRollback = () -> new IllegalStateException("synthetic rollback failure");
      try (ChainDb db = x.db) {
        assertThrows(IllegalStateException.class, x.f::selectAndMaybeSwitch);
        x.assertNothingRemembered();
      }
    }
  }

  @Test
  @Timeout(120)
  void theLeiosEnforceParkIsRethrownAndAppliedAgainOnTheNextTick(@TempDir Path dir) {
    try (Node node = new Node(false)) {
      Fixture x = new Fixture(dir, 2160, 3, 2);
      x.sink.failAllApplies = () -> new LeiosCertRbParkedException("synthetic park");
      try (ChainDb db = x.db) {
        assertTrue(x.f.runSelectionTick(x.f::selectAndMaybeSwitch));
        long afterFirst = x.sink.applies();
        assertTrue(x.f.runSelectionTick(x.f::selectAndMaybeSwitch));

        assertEquals(2, x.f.selectionTickErrors());
        assertTrue(x.sink.applies() > afterFirst, "the same block is presented again");
        x.assertNothingRemembered();
      }
    }
  }

  @Test
  @Timeout(120)
  void aFailureWhileOurOwnBlocksArePutBackStaysLoudAndLeavesAPrefixOfOurChain(@TempDir Path dir) {
    try (Node node = new Node(false);
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 5);
      byte[] hash3 = hashOf(ours.get(3));
      List<byte[]> fork = branch(hash3, 4, 410, 3, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(fork.get(0), () -> new IllegalStateException("synthetic failure"));
      // The sink never saw our blocks, so the first apply of slot 500 is the put-back.
      sink.failApplyOfSlotFromNth.put(500L, 1);
      AdoptFailureSupport.FetchSession failingPeer = new AdoptFailureSupport.FetchSession(fork);
      MultiPeerFollower f = follower(db, sink, Map.of("failingPeer", failingPeer), 5_000L);
      register(f, "failingPeer", hash3, fork, failingPeer);
      long before = failures();

      assertTrue(f.runSelectionTick(f::selectAndMaybeSwitch), "the failure is loud");

      assertArrayEquals(
          hashOf(ours.get(4)), db.tip().orElseThrow().hash(), "a prefix of our own chain");
      assertEquals(0, f.refusedAtAdoptCount());
      assertTrue(f.registry().candidateTips().containsKey("failingPeer"));
      assertTrue(failingPeer.closers.isEmpty());
      assertEquals(before, failures());
    }
  }

  // ------------------------------------------------- stale-own-fork re-anchor (ENFORCE)

  @Test
  @Timeout(60)
  void aBlockRejectedDuringTheStaleOwnForkReanchorEndsItsConnectionAndKeepsOurChain(
      @TempDir Path dir) {
    try (Node node = new Node(false);
        ChainDb db = ourChain(dir)) {
      byte[] ancestor = db.tip().orElseThrow().hash(); // block 3
      byte[] prev = ancestor;
      long slot = 310;
      byte[] ourTip = null;
      for (long n = 4; n <= 8; n++) { // our private fork, blocks 4..8
        byte[] h = hdr(n, slot, prev, 0x40);
        db.addBlock(toBlock(h));
        prev = hashOf(h);
        ourTip = prev;
        slot += 10;
      }
      List<byte[]> net = new ArrayList<>(); // blocks 4..7, fresher by final slot
      prev = ancestor;
      slot = 560 - 20 * 3;
      for (long n = 4; n <= 7; n++) {
        byte[] h = hdr(n, slot, prev, 0x4A);
        net.add(h);
        prev = hashOf(h);
        slot += 20;
      }
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(net.get(0), () -> new IllegalStateException("synthetic failure"));
      AdoptFailureSupport.FetchSession session = new AdoptFailureSupport.FetchSession(net);
      MultiPeerConfig config =
          MultiPeerConfig.builder()
              .wallClockSlot(() -> 5000L)
              .staleForkReanchor(StaleForkReanchorMode.ENFORCE)
              .build();
      MultiPeerFollower f =
          new MultiPeerFollower(
              db,
              new ReorgCoordinator(db, sink),
              new MultiPeerSelection(ChainOrder.conway(), true),
              validatorFactory(true),
              8,
              addr -> session,
              Point.ORIGIN,
              0L,
              config);
      register(f, "P", ancestor, net, session);
      f.primeDeliveryDroughtForTest(System.currentTimeMillis() - 60_000, 3);
      long before = failures();

      assertDoesNotThrow(f::selectAndMaybeSwitch);

      assertArrayEquals(ourTip, db.tip().orElseThrow().hash(), "our chain is as before");
      assertFalse(f.registry().candidateTips().containsKey("P"));
      assertEquals(1, session.closers.size(), "its connection is ended");
      assertEquals(before + 1, failures());
    }
  }
}
