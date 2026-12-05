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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.p2p.LedgerPeerSource;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S4d (fold-l0 §4): the concurrent readers see one consistent block under a fold. The four
 * moved shapes — the treasury supplier (LedgerStage:705), the peer-selection relay sample
 * (PeerSelectionStage:147), the egress relay supplier (FullNodeMain:875) and the Leios epoch
 * poll (LeiosBootWiring:949) — all read through the adopted tip. Stepped hand-in-hand with
 * the fold, every shape names the block just applied; free-running against the fold, no read
 * throws and every answer belongs to exactly one block (no tear).
 */
final class LiveLedgerConsistentReadersTest {

  @TempDir Path dir;

  /** The four production read shapes over one ledger, as wired in S4a/S4c/S4d. */
  private record Readers(
      java.util.function.LongSupplier treasury,
      java.util.function.Supplier<List<com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays>> peerPools,
      java.util.function.Supplier<List<com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays>> egressPools,
      java.util.function.LongSupplier epoch) {}

  private static Readers readersOver(LiveLedger live, LedgerStateTracker tracker) {
    LedgerReadGate peerGate =
        LedgerReadGate.overLive(() -> live, LedgerReadGate.over(tracker, tracker::ledgerState));
    LedgerReadGate egressGate =
        LedgerReadGate.overLive(() -> live, LedgerReadGate.over(tracker, tracker::ledgerState));
    return new Readers(
        // LedgerStage:705 — the enactor's treasury pot.
        () -> live.tip().treasury().orElse(0L),
        // PeerSelectionStage:147 — the relay sample's pure ledger projection.
        () -> peerGate.read(LedgerPeerSource::poolRelays),
        // FullNodeMain:875 — the egress relay supplier.
        () -> egressGate.read(LedgerPeerSource::poolRelays),
        // LeiosBootWiring:949 — the committee refresher's epoch poll.
        () -> live.tip().epoch());
  }

  @Test
  void allFourShapesNameEachAppliedBlock() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger live = stack.ledger();
      LedgerStateTracker tracker = stack.tracker();
      Readers readers = readersOver(live, tracker);

      Object gate = new Object();
      int[] applied = {0};
      int[] checked = {0};
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread writer =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      for (long s = 1; s <= 6; s++) {
                        live.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
                        synchronized (gate) {
                          applied[0] = (int) s;
                          gate.notifyAll();
                          while (checked[0] < s) {
                            gate.wait(10_000);
                          }
                        }
                      }
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });

      for (long s = 1; s <= 6; s++) {
        synchronized (gate) {
          while (applied[0] < s) {
            gate.wait(10_000);
          }
        }
        // The writer is parked: no fold is in flight, so every shape must name block s exactly.
        LedgerPoint tip = live.tip().point();
        assertEquals(TrackerLiveLedgerFixtures.pointAt(s), tip, "tip at block " + s);
        assertEquals(
            tracker.treasuryInEpoch(tracker.currentEpoch()).orElse(0L),
            readers.treasury().getAsLong(),
            "treasury at block " + s);
        assertEquals(tracker.currentEpoch(), readers.epoch().getAsLong(), "epoch at block " + s);
        List<com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays> direct =
            LedgerPeerSource.poolRelays(tracker.ledgerState());
        assertEquals(direct, readers.peerPools().get(), "peer relays at block " + s);
        assertEquals(direct, readers.egressPools().get(), "egress relays at block " + s);
        synchronized (gate) {
          checked[0] = (int) s;
          gate.notifyAll();
        }
      }
      writer.join(60_000);
      if (failure.get() != null) {
        throw new AssertionError("fold failed", failure.get());
      }
    }
  }

  @Test
  void freeRunningReadsNeverTear() throws Exception {
    // Robustness, not exactness, leg (Fable R1: the exactness leg is the hand-in-hand test
    // above): on this seeded fixture the pots carry no treasury and no pools ever register, so
    // every shape is constant across the walk — the property pinned here is that 400
    // free-running rounds against a live fold neither throw nor observe a non-monotonic tip
    // nor a value outside the walk's constant answer (any tear would surface as neither).
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger live = stack.ledger();
      Readers readers = readersOver(live, stack.tracker());
      // The walk's constant answer, read quiescent before the fold starts (seeded pots, no
      // pools ever register, epoch 0 throughout): the property below is constancy under race.
      long expectedEpoch = stack.tracker().currentEpoch();
      long expectedTreasury =
          stack.tracker().treasuryInEpoch(expectedEpoch).orElse(0L);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      LedgerPoint last = null;
                      for (int i = 0; i < 400; i++) {
                        long treasury = readers.treasury().getAsLong();
                        long epoch = readers.epoch().getAsLong();
                        assertNotNull(readers.peerPools().get());
                        assertNotNull(readers.egressPools().get());
                        LedgerPoint at = live.tip().point();
                        if (last != null && at.slot() < last.slot()) {
                          throw new AssertionError(
                              "tip moved backwards under the fold: " + last + " then " + at);
                        }
                        last = at;
                        if (epoch != expectedEpoch || treasury != expectedTreasury) {
                          throw new AssertionError(
                              "shape left the walk's constant answer: epoch=" + epoch
                                  + " treasury=" + treasury + " at " + at);
                        }
                      }
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });
      for (long s = 1; s <= 6; s++) {
        live.apply(TrackerLiveLedgerFixtures.blockAt(stack, s));
      }
      reader.join(60_000);
      if (failure.get() != null) {
        throw new AssertionError("concurrent read failed", failure.get());
      }
    }
  }
}
