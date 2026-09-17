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
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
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
 * LeiosAnnouncementBlockSink}) sits on the follow/adoption path and sees the self-forged block only
 * via the WP11 reorg heal at the NEXT adoption — routinely after the {@code [announce+3,
 * announce+7]} window. Live: bean announced EB {@code 7d70cc05…} in rb {@code 66a45931…} (canonical
 * block 52304, slot 1236567) and cast ZERO votes on it, despite its own tip being the announcer the
 * entire time and the closure being held locally. Fix: {@link
 * LeiosAnnouncementBlockSink#observeForged} registers the announcement AT FORGE TIME
 * (ProducerWiring onForged), idempotent with the heal's later re-delivery.
 *
 * <p><b>(A) The skip counters were drowned by catch-up backlog.</b> Post-restart, 1327/1327
 * announcements were counted tip-not-announcer and the first-3 diagnostics were exhausted by
 * historical RBs whose windows had closed ~70,000 slots earlier — masking the fresh-miss signal.
 * The sweep now classifies a window already {@code >}{@link
 * LeiosProducerService#FRESH_SKIP_HORIZON_SLOTS} slots past at classification as {@code
 * expired-backlog}, keeping the per-gate counters (and the diagnostics budget) for actionable
 * misses. The 🌿 status line is also periodic now (~60 s), not refresh-only.
 */
final class Regression_wp14_self_forged_announcement_unvotable {

  /** The live magic-164 respin params: window [announce+3, announce+7], τ=3/4, σ_c=1/1. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /**
   * The epoch the live slots this regression replays (≈1.24 M, under {@link
   * LeiosTestStake#DEVNET_EPOCHS}) fall in. A committee may only vote for slots inside the epoch it
   * was derived for, so the fixture is built for the epoch its own slots belong to — otherwise
   * every assertion below would pass or fail for the epoch binding rather than for the closure gate
   * it is about.
   */
  private static final long LIVE_EPOCH = LeiosTestStake.DEVNET_EPOCHS.applyAsLong(1_240_486L);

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
                  LIVE_EPOCH,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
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
   * (WP15) The REAL closure check: bean forges its own EB through the PRODUCTION announce path
   * ({@code announceOverflow} — packing from an armed mempool, publishing into the producer store,
   * mirroring into the demo store), the forge-time observation registers the announcing RB, and the
   * pulse inside the window must cast — through {@code closureHeld} as production evaluates it.
   * Live (be06f3736): our own announcing block 52427 (rb {@code 41ec2710…}, EB {@code fd800ac8…},
   * 12 refs) classified <b>no-closure</b> despite the producer having forged and persisted the EB
   * itself — a self-forged EB's closure is held BY CONSTRUCTION. (The WP14 test above populated the
   * closure via the FETCH sink, so it never exercised the self-forge deposit path.)
   */
  @Test
  void selfForgedEbClosureIsHeldByConstructionThroughTheRealAnnouncePath() {
    // An ARMED mempool holding one forgeable tx — announceOverflow must really forge the EB.
    byte[] inputId = hash32(50);
    java.util.Map<
            com.zw3rk.bean.ledger.conway.Transaction.Input,
            com.zw3rk.bean.ledger.conway.UtxoEntry>
        tipUtxo = new HashMap<>();
    tipUtxo.put(
        new com.zw3rk.bean.ledger.conway.Transaction.Input(inputId, 0),
        com.zw3rk.bean.ledger.conway.UtxoEntry.ofCoin(10_000_000));
    Mempool mempool =
        new Mempool(
            tipUtxo, new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0), 0, 1 << 20);
    byte[] rawBody =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr29())
            .writeUInt(1)
            .writeUInt(10_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] txCbor =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    assertTrue(mempool.admit(txCbor) instanceof Mempool.Accepted, "the forgeable tx is admitted");

    List<PoolStake> dist = List.of(new PoolStake(pool(0), 100), new PoolStake(pool(40), 300));
    LeiosProducerService svc =
        LeiosProducerService.build(
                LIVE_EPOCH,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(pool(0))),
                List.of(pool(0)),
                PARAMS,
                mempool,
                new LeiosProducerStore())
            .orElseThrow();
    List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    svc.enableDemoWire().setVoteObserver(diffused::addAll);

    // THE PRODUCTION ANNOUNCE PATH: forge the EB from the overflow, persist + mirror, build the
    // header announcement — exactly what the ForgeLoop announce source invokes.
    long announceSlot = 1_240_486L; // the live block 52427 announce slot
    Optional<byte[]> announcement = svc.announceOverflow(announceSlot, mempool.snapshot());
    assertTrue(announcement.isPresent(), "the armed overflow forges + announces an EB");

    // The forge: a v2 block carrying THIS announcement in header field 11; bean's tip is its own
    // fresh block; the forge-time observation (WP14) registers the context.
    SyntheticLeiosBlocks.Built forged =
        SyntheticLeiosBlocks.v2Block(
            52_427L, announceSlot, hash32(4), announcement.get(), false, null, List.of());
    svc.setSelectedTipSupplier(() -> Optional.of(forged.headerHash()));
    LeiosAnnouncementBlockSink.observeForged(
        svc, announceSlot, forged.headerHash(), forged.block());

    // The pulse inside [announce+3, announce+7]: the closure is held BY CONSTRUCTION (we forged
    // the EB), so the local seat MUST vote — the live no-closure skip on rb 41ec2710 is the bug.
    svc.onVoteTick(announceSlot + 3);
    assertEquals(
        1, diffused.size(), "self-forged EB closure held by construction — the seat votes");
    svc.onVoteTick(announceSlot + 8); // deadline passed — the sweep must NOT count no-closure
    assertEquals(0, svc.voteSkipNoClosure(), "no no-closure skip for our own announced EB");
  }

  private static byte[] addr29() {
    byte[] a = new byte[29];
    java.util.Arrays.fill(a, (byte) 0x60);
    return a;
  }

  /**
   * (A) Backlog classification: a window already long past at classification is counted {@code
   * expired-backlog}, NOT {@code tip-not-announcer}; a fresh miss keeps the real per-gate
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
