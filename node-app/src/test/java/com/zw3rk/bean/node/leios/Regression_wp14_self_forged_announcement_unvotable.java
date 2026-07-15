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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.BlockSink;
import com.zw3rk.bean.node.LeiosAnnouncementBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * Regression (WP14, live vote stall 2026-07-15) — two connected defects on the round-8 bundle:
 *
 * <p><b>(B) A SELF-forged announcing RB was unvotable by bean's own seats.</b> The forge appends
 * the block to the ChainDb only (WP11); the announcement observer ({@link
 * LeiosAnnouncementBlockSink}) sits on the follow/adoption path and sees the self-forged block
 * only via the WP11 reorg heal at the NEXT adoption — routinely after the {@code [announce+3,
 * announce+7]} window. Live: bean announced EB {@code 7d70cc05…} in rb {@code 66a45931…}
 * (canonical block 52304, slot 1236567) and cast ZERO votes on it, despite its own tip being the
 * announcer the entire time and the closure being held locally. Fix: {@link
 * LeiosAnnouncementBlockSink#observeForged} registers the announcement AT FORGE TIME
 * (ProducerWiring onForged), idempotent with the heal's later re-delivery.
 *
 * <p><b>(A) The skip counters were drowned by catch-up backlog.</b> Post-restart, 1327/1327
 * announcements were counted tip-not-announcer and the first-3 diagnostics were exhausted by
 * historical RBs whose windows had closed ~70,000 slots earlier — masking the fresh-miss signal.
 * The sweep now classifies a window already {@code >}{@link
 * LeiosProducerService#FRESH_SKIP_HORIZON_SLOTS} slots past at classification as
 * {@code expired-backlog}, keeping the per-gate counters (and the diagnostics budget) for
 * actionable misses. The 🌿 status line is also periodic now (~60 s), not refresh-only.
 */
final class Regression_wp14_self_forged_announcement_unvotable {

  /** The live magic-164 respin params: window [announce+3, announce+7], τ=3/4, σ_c=1/1. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] hash32(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** One local pool (stake 100) + a remote (stake 300); diffused votes collected. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 300));
      svc =
          LeiosProducerService.build(
                  dist, List.of(p0), PARAMS, emptyMempool(), new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
    }

    /** Hold the EB's closure locally, as the producer's own forge does for its announced EB. */
    EndorserBlock holdClosure(long announceSlot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32(90), 48)));
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(announceSlot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
      return eb;
    }
  }

  /**
   * (B) The forge-time observation makes a self-forged announcing RB votable IN its window: bean
   * forges (tip = its own fresh block, closure held), {@code observeForged} registers the
   * announcement from the raw forged block, and the next pulse inside {@code [announce+3,
   * announce+7]} casts the local seat's vote. Before the fix nothing registered the RB until the
   * heal's later adoption delivery — after the window — so zero self-votes were possible.
   */
  @Test
  void selfForgedAnnouncementIsVotableWithinItsWindow() {
    Harness h = new Harness();
    long announceSlot = 1_236_567L; // the live rb 66a45931… announce slot
    EndorserBlock eb = h.holdClosure(announceSlot);

    // The forge: a v2 announcing block whose header field 11 names the announced EB.
    SyntheticLeiosBlocks.Built forged =
        SyntheticLeiosBlocks.v2Block(
            52_304L,
            announceSlot,
            hash32(1),
            SyntheticLeiosBlocks.announcement(eb.id(), 482),
            false,
            null,
            List.of());
    // Bean's tip IS its own block the instant the ForgeLoop appends it.
    h.tip = Optional.of(forged.headerHash());

    // THE FIX (WP14): the onForged hook observes the announcement at forge time.
    LeiosAnnouncementBlockSink.observeForged(
        h.svc, announceSlot, forged.headerHash(), forged.block());

    // The vote pulse inside the window casts our seat's vote for our own RB.
    h.svc.onVoteTick(announceSlot + 3);
    assertEquals(1, h.diffused.size(), "the local seat votes on bean's OWN announced EB");
    assertTrue(
        java.util.Arrays.equals(h.diffused.get(0).rbHash(), forged.headerHash()),
        "the vote names the self-forged announcing RB");

    // Idempotence with the heal: the adoption path re-delivers the same block later — no
    // duplicate context, no tally reset, no double vote.
    long before = h.svc.rbAnnouncementsObserved();
    new LeiosAnnouncementBlockSink(new NullSink(), () -> h.svc)
        .applyBlock(new LedgerPoint(announceSlot, forged.headerHash()), forged.block());
    assertEquals(before, h.svc.rbAnnouncementsObserved(), "heal re-delivery is a no-op");
    h.svc.onVoteTick(announceSlot + 4);
    assertEquals(1, h.diffused.size(), "still exactly one vote per (pool, RB)");
  }

  /**
   * (A) Backlog classification: a window already long past at classification is counted
   * {@code expired-backlog}, NOT {@code tip-not-announcer}; a fresh miss keeps the real per-gate
   * classification. This is what un-drowns the live counters (1327/1327 catch-up pollution).
   */
  @Test
  void catchUpBacklogWindowsDoNotPolluteTheFreshGateCounters() {
    Harness h = new Harness();
    // A historical RB re-observed during catch-up: window closed tens of thousands of slots ago.
    h.svc.onRbAnnouncement(hash32(2), 1_164_307L, hash32(60));
    // A fresh RB whose window just closed (deadline within the fresh horizon).
    h.svc.onRbAnnouncement(hash32(3), 1_234_300L, hash32(61));

    h.svc.onVoteTick(1_234_310L); // now: fresh deadline (announce+7) 3 slots past; backlog ancient
    assertEquals(1, h.svc.voteSkipExpiredBacklog(), "the catch-up RB is backlog, not a gate miss");
    assertEquals(
        1, h.svc.voteSkipTipNotAnnouncer(), "the fresh miss keeps the real classification");
  }

  /** (A) The periodic status cadence: armed on the first tick, due once per period after. */
  @Test
  void periodicStatusIsDueOncePerPeriod() {
    Harness h = new Harness();
    long t0 = 1_000_000L;
    assertFalse(h.svc.statusLogDue(t0), "first tick arms, never prints at boot");
    assertFalse(h.svc.statusLogDue(t0 + 1_000), "within the period — quiet");
    assertTrue(
        h.svc.statusLogDue(t0 + LeiosProducerService.STATUS_LOG_EVERY_MILLIS),
        "one period later — due");
    assertFalse(h.svc.statusLogDue(t0 + LeiosProducerService.STATUS_LOG_EVERY_MILLIS + 1_000));
    assertTrue(h.svc.status().contains("expired-backlog="), "the new bucket rides the 🌿 line");
  }

  /** A no-op delegate for the heal re-delivery check. */
  private static final class NullSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
