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
package com.zw3rk.bean.network.protocols.peersharing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC15: every PeerSharing reply was the first {@code n} entries of a fixed order, forever — every
 * requester learned the same few peers and a repeat request taught nothing. Upstream's {@code
 * computePeerSharingPeers} (ouroboros-network 1.2.0.0 {@code PeerSharing.hs:198-237}) orders the
 * shareable set by a salted hash, re-salts every 823 s, and caps a reply at 10. (Upstream does not
 * add the node's own address; amaru does — not adopted.)
 */
final class Regression_hc15_peersharing_salted_selection {

  private static List<PeerAddress> pool(int n) {
    List<PeerAddress> pool = new ArrayList<>();
    for (int i = 1; i <= n; i++) {
      pool.add(new PeerAddress.Ipv4(0x0A000000L + i, 3000 + i));
    }
    return pool;
  }

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  /**
   * (−) Over the wire, with the default (node-wide) selection: a request for 10 of 20 shareable
   * peers is not the source's first 10, and a request for 255 is capped at upstream's 10. (The
   * chance a random salt picks exactly the first 10 is 1 in 184,756.)
   */
  @Test
  @Timeout(15)
  void aReplyIsNotTheSourcePrefixAndIsCappedAtTen() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    List<PeerAddress> pool = pool(20);
    Thread.ofVirtual()
        .start(
            new PeerSharingServer(
                    serverMux.responderChannel(MiniProtocolId.PEER_SHARING), amount -> pool)
                ::run);
    PeerSharingClient client = new PeerSharingClient(clientMux.channel(MiniProtocolId.PEER_SHARING));

    List<PeerAddress> ten = client.requestPeers(10);
    assertEquals(10, ten.size());
    assertNotEquals(Set.copyOf(pool.subList(0, 10)), Set.copyOf(ten), "not the fixed prefix");
    assertTrue(pool.containsAll(ten));
    assertEquals(10, client.requestPeers(255).size(), "ps_POLICY_PEER_SHARE_MAX_PEERS caps at 10");
    client.done();
  }

  /** (+) Within one sticky period the answer is stable; after it the salt — and answer — moves. */
  @Test
  void theAnswerIsStickyThenReSalted() {
    AtomicLong now = new AtomicLong();
    PeerShareSelection selection =
        new PeerShareSelection(new SplittableRandom(7), now::get, 1_000L);
    List<PeerAddress> pool = pool(40);
    List<PeerAddress> first = selection.select(pool, 10);
    now.set(999L);
    assertEquals(first, selection.select(pool, 10), "same salt inside the sticky period");
    boolean moved = false;
    for (int round = 1; round <= 5 && !moved; round++) {
      now.set(round * 1_000L);
      moved = !Set.copyOf(first).equals(Set.copyOf(selection.select(pool, 10)));
    }
    assertTrue(moved, "a fresh salt picks a different subset");
  }

  /** (+) Two nodes (two salts) over the same set answer differently; a small set is all shared. */
  @Test
  void differentSaltsDifferAndSmallSetsAreShared() {
    List<PeerAddress> pool = pool(40);
    RandomGenerator a = new SplittableRandom(1);
    RandomGenerator b = new SplittableRandom(2);
    List<PeerAddress> fromA = new PeerShareSelection(a, () -> 0L, 1_000L).select(pool, 10);
    List<PeerAddress> fromB = new PeerShareSelection(b, () -> 0L, 1_000L).select(pool, 10);
    assertNotEquals(Set.copyOf(fromA), Set.copyOf(fromB));
    List<PeerAddress> three = pool(3);
    assertEquals(
        Set.copyOf(three),
        Set.copyOf(new PeerShareSelection(a, () -> 0L, 1_000L).select(three, 10)));
    assertEquals(List.of(), new PeerShareSelection(a, () -> 0L, 1_000L).select(three, 0));
  }

  /**
   * (+) Adding one peer to the set changes the answer by at most that peer (upstream's
   * "small perturbation" property of a salted-hash order).
   */
  @Test
  void addingOnePeerMovesTheAnswerByAtMostOne() {
    PeerShareSelection selection =
        new PeerShareSelection(new SplittableRandom(3), () -> 0L, Long.MAX_VALUE / 4);
    List<PeerAddress> pool = pool(30);
    List<PeerAddress> before = selection.select(pool, 10);
    List<PeerAddress> grown = new ArrayList<>(pool);
    grown.add(new PeerAddress.Ipv4(0x0B000001L, 4001));
    List<PeerAddress> after = selection.select(grown, 10);
    long kept = after.stream().filter(before::contains).count();
    assertTrue(kept >= 9, "kept " + kept + " of 10");
  }
}
