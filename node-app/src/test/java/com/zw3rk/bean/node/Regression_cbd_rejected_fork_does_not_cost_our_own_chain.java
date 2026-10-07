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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A candidate that forks below our tip and has a block rejected at adoption never costs us our own
 * chain: the blocks the switch displaced are put back, whichever branch block failed. Upstream
 * never trades its chain for a prefix that is not preferred; a preferred prefix is offered again by
 * any peer that is on it ({@code ouroboros-consensus release-ouroboros-consensus-4.2.0.0,
 * Storage/ChainDB/Impl/ChainSel.hs:1313-1344}). A forward extension keeps its valid prefix, because
 * the prefix extends our chain.
 */
final class Regression_cbd_rejected_fork_does_not_cost_our_own_chain {

  private static long failures() {
    return PeerThreadFailures.shared().failures(MultiPeerFollower.BRANCH_ADOPT_ROLE);
  }

  /** Our chain 0..5; a three-block fork (blocks 4', 5', 6') off block 3, one block longer. */
  private void forkBelowTip(Path dir, int failIndex) {
    try (ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 5);
      byte[] hash3 = hashOf(ours.get(3));
      List<byte[]> fork = branch(hash3, 4, 410, 3, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(fork.get(failIndex), () -> new IllegalStateException("synthetic failure"));
      AdoptFailureSupport.FetchSession failingPeer = new AdoptFailureSupport.FetchSession(fork);
      MultiPeerFollower f = follower(db, sink, Map.of("failingPeer", failingPeer), 5_000L);
      register(f, "failingPeer", hash3, fork, failingPeer);
      long before = failures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch), "no exception leaves the pass");

      assertArrayEquals(hashOf(ours.get(5)), db.tip().orElseThrow().hash(), "our old tip is back");
      assertTrue(db.get(hashOf(ours.get(4))).isPresent(), "our block 4 is stored");
      assertTrue(db.get(hashOf(ours.get(5))).isPresent(), "our block 5 is stored");
      assertFalse(db.get(hashOf(fork.get(0))).isPresent(), "the candidate's block is not stored");
      List<String> events = sink.events;
      assertTrue(events.contains("rollback:300"), "the sink was rolled back to the fork point");
      assertEquals(
          List.of("apply:400", "apply:500"),
          events.subList(events.size() - 2, events.size()),
          "and then our own blocks were applied again");
      assertEquals(before + 1, failures());
      assertFalse(f.registry().candidateTips().containsKey("failingPeer"));
      assertEquals(1, f.refusedAtAdoptCount());
    }
  }

  @Test
  @Timeout(120)
  void aFirstBranchBlockThatFailsLeavesOurChainAsItWas(@TempDir Path dir) {
    forkBelowTip(dir, 0);
  }

  @Test
  @Timeout(120)
  void aSecondBranchBlockThatFailsLeavesOurChainAsItWas(@TempDir Path dir) {
    forkBelowTip(dir, 1);
  }

  @Test
  @Timeout(120)
  void aValidLongerForkBelowTheTipIsStillAdopted(@TempDir Path dir) {
    try (ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 5);
      byte[] hash3 = hashOf(ours.get(3));
      List<byte[]> fork = branch(hash3, 4, 410, 3, 0x42);
      AdoptFailureSupport.Sink sink = new AdoptFailureSupport.Sink();
      AdoptFailureSupport.FetchSession peer = new AdoptFailureSupport.FetchSession(fork);
      MultiPeerFollower f = follower(db, sink, Map.of("peer", peer), 5_000L);
      register(f, "peer", hash3, fork, peer);
      long before = failures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertArrayEquals(hashOf(fork.get(2)), db.tip().orElseThrow().hash());
      assertTrue(peer.closers.isEmpty());
      assertEquals(before, failures());
      assertEquals(0, f.refusedAtAdoptCount());
    }
  }

  @Test
  @Timeout(120)
  void aForwardExtensionKeepsItsValidPrefixAndTheFailingPeerIsDropped(@TempDir Path dir) {
    try (ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] hash3 = hashOf(ours.get(3));
      List<byte[]> ext = branch(hash3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(ext.get(1), () -> new IllegalStateException("synthetic failure"));
      AdoptFailureSupport.FetchSession peer = new AdoptFailureSupport.FetchSession(ext);
      MultiPeerFollower f = follower(db, sink, Map.of("peer", peer), 5_000L);
      register(f, "peer", hash3, ext, peer);
      long before = failures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertArrayEquals(
          hashOf(ext.get(0)), db.tip().orElseThrow().hash(), "the valid first block stays adopted");
      assertFalse(db.get(hashOf(ext.get(1))).isPresent());
      assertFalse(f.registry().candidateTips().containsKey("peer"), "the peer is dropped");
      assertEquals(before + 1, failures());
    }
  }

  @Test
  @Timeout(120)
  void aValidCandidateLongerThanTheKeptPrefixIsAdoptedInTheSamePass(@TempDir Path dir) {
    try (ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] hash3 = hashOf(ours.get(3));
      List<byte[]> p1 = branch(hash3, 4, 410, 4, 0x42); // blocks 4..7, the second one fails
      List<byte[]> p2 = branch(hash3, 4, 450, 3, 0x43); // blocks 4'..6', valid
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(p1.get(1), () -> new IllegalStateException("synthetic failure"));
      AdoptFailureSupport.FetchSession s1 = new AdoptFailureSupport.FetchSession(p1);
      AdoptFailureSupport.FetchSession s2 = new AdoptFailureSupport.FetchSession(p2);
      MultiPeerFollower f = follower(db, sink, Map.of("p1", s1, "p2", s2), 5_000L);
      register(f, "p1", hash3, p1, s1);
      register(f, "p2", hash3, p2, s2);
      long before = failures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertArrayEquals(
          hashOf(p2.get(2)), db.tip().orElseThrow().hash(), "the valid candidate is the tip");
      assertFalse(f.registry().candidateTips().containsKey("p1"), "the failing peer is dropped");
      assertTrue(s2.closers.isEmpty(), "the valid candidate's session is open");
      assertEquals(before + 1, failures());
    }
  }
}
