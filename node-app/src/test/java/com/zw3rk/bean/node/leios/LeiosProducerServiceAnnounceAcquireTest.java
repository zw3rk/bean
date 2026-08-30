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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Announcement-triggered closure acquisition — the fix for the biggest recoverable bucket a
 * live-producer vote audit found: ~13 rows per 2.5h where the network voted and bean missed
 * because NO acquisition ever started (the standing EB link missed the offer, and nothing else
 * triggers a fetch — the demo-wire offer and the CertRB fold backstop are the only other
 * triggers). This wires a THIRD trigger: the announcement itself, gated on freshness so a
 * catch-up replay (which announces the whole chain in minutes) never dials a dead ladder.
 *
 * <p>Voting itself is untouched — only whether a throwaway-connection acquisition ladder gets
 * STARTED at announce time, before any offer or CertRB arrives.
 */
final class LeiosProducerServiceAnnounceAcquireTest {

  /** The respin params the live magic-164 path uses: window [announce+3, announce+7]. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private static byte[] eb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 5 + i);
    }
    return b;
  }

  private static LeiosProducerService newService() {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(dist),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void freshAnnouncementWithoutClosureEscalatesExactlyOnce() {
    LeiosProducerService svc = newService();
    List<DemoPoint> escalated = new CopyOnWriteArrayList<>();
    svc.setAnnouncedClosureAcquirer(escalated::add);

    long rbSlot = 1000;
    svc.onVoteTick(rbSlot); // stamps lastSweptSlot BEFORE the announcement — the freshness gate
    svc.onRbAnnouncement(rb(1), rbSlot, eb(1));

    assertEquals(
        List.of(new DemoPoint(rbSlot, eb(1))),
        escalated,
        "exactly one escalation, naming the announcing RB's slot and EB hash");
  }

  @Test
  void staleCatchUpAnnouncementPastTheDeadlineNeverEscalates() {
    LeiosProducerService svc = newService();
    List<DemoPoint> escalated = new CopyOnWriteArrayList<>();
    svc.setAnnouncedClosureAcquirer(escalated::add);

    long rbSlot = 1000;
    long deadline = PARAMS.voteDeadlineSlot(rbSlot);
    svc.onVoteTick(deadline + 1); // catch-up/replay: the vote window is already long gone
    svc.onRbAnnouncement(rb(2), rbSlot, eb(2));

    assertEquals(
        List.of(),
        escalated,
        "a stale announcement must never dial a ladder — a catch-up replay would dial thousands");
  }

  @Test
  void announcementWhoseClosureIsAlreadyHeldNeverEscalates() {
    LeiosProducerService svc = newService();
    List<DemoPoint> escalated = new CopyOnWriteArrayList<>();
    svc.setAnnouncedClosureAcquirer(escalated::add);

    long rbSlot = 1000;
    DemoPoint point = new DemoPoint(rbSlot, eb(3));
    svc.enableDemoWire().putTxs(point, List.of(new byte[] {1, 2, 3}));

    svc.onVoteTick(rbSlot);
    svc.onRbAnnouncement(rb(3), rbSlot, eb(3));

    assertEquals(List.of(), escalated, "the closure is already held — nothing to acquire");
  }

  @Test
  void redeliveredAnnouncementForTheSameRbEscalatesOnlyOnce() {
    LeiosProducerService svc = newService();
    List<DemoPoint> escalated = new CopyOnWriteArrayList<>();
    svc.setAnnouncedClosureAcquirer(escalated::add);

    long rbSlot = 1000;
    byte[] rbHash = rb(4);
    svc.onVoteTick(rbSlot);
    svc.onRbAnnouncement(rbHash, rbSlot, eb(4));
    svc.onRbAnnouncement(rbHash, rbSlot, eb(4)); // re-delivery of the same announcing RB

    assertEquals(1, escalated.size(), "one escalation per announcing RB, not per delivery");
  }
}
