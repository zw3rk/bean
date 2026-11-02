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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTiming;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w44: bean casts by the vote window the governed keys 40/41 set, compared as wall-clock
 * instants from the announcing slot's onset, with the timing read from the tip's parameters when
 * the closure arrives (ouroboros-consensus {@code 2416493b} {@code LeiosVoting.hs:179-211, :321,
 * :377}; {@code LeiosDemoTypes.hs:2805-2826}; {@code Shelley/Ledger/Ledger.hs:975}). Before, bean
 * cast by the fixed rc-2026w43 window {@code [announce+3, announce+7]} whatever the keys said.
 */
final class Regression_w44_vote_window_follows_governed_params {

  private static final long ANNOUNCE = 1_000;

  /** The epoch length of {@link LeiosTestStake#DEVNET_EPOCHS}. */
  private static final long EPOCH = 86_400;

  /** A slot onset in the {@code leios} net's frame (systemStart 2026-10-18T00:00Z). */
  private static final long SYSTEM_START_MS = 1_792_281_600_000L;

  /** key 40/41/42 = {@code a}/{@code v}/{@code d} ms, 1 s slots, as the schedule converts them. */
  private static LeiosParams params(long a, long v, long d) {
    return LeiosParams.fromDijkstraGenesis(a, v, d, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
  }

  private static final LeiosParams LIVE = params(1000, 4000, 7000);
  private static final LeiosParams F6 = params(1000, 3800, 6800);
  private static final LeiosParams F7 = params(1000, 1100, 4100);
  private static final LeiosParams HDR15 = params(1500, 4000, 7000);

  private static byte[] bytes(int n, int fill) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  private static LeiosProducerService service(LeiosParams boot, LongFunction<LeiosParams> source) {
    byte[] pool = bytes(28, 0x21);
    List<byte[]> locals = List.of(pool);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
                LeiosTestStake.operators(locals),
                locals,
                boot,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow(() -> new IllegalStateException("a 1-pool stake must build"));
    if (source != null) {
      svc.setParamsSource(source);
    }
    svc.setVoteWindowWatch(new LeiosVoteWindowWatch()); // no override, whatever the JVM says
    return svc;
  }

  private static LeiosProducerService service(LeiosParams p) {
    return service(p, null);
  }

  /** Announce an EB at {@code slot} whose closure is held, with the announcer as the tip. */
  private static byte[] announceHeld(LeiosProducerService svc, int tag, long slot) {
    byte[] rbHash = bytes(32, tag);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(bytes(32, tag + 1), 3)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().ebFetched(eb, List.of());
    svc.setSelectedTipSupplier(() -> Optional.of(rbHash.clone()));
    return rbHash;
  }

  /** Whether one vote tick at slot {@code now} casts, on a fresh service under {@code p}. */
  private static boolean castsAtSlot(LeiosParams p, long now) {
    LeiosProducerService svc = service(p);
    announceHeld(svc, 0x30, ANNOUNCE);
    svc.onVoteTick(now);
    return svc.status().contains("votes cast=1");
  }

  /** As {@link #castsAtSlot}, judged at the wall-clock instant onset + {@code offsetMs}. */
  private static boolean castsAtOffset(LeiosParams p, LeiosVoteWindowWatch watch, long offsetMs) {
    LeiosProducerService svc = service(p);
    if (watch != null) {
      svc.setVoteWindowWatch(watch);
    }
    svc.setSlotStartMillis(slot -> SYSTEM_START_MS + slot * 1000);
    long onset = SYSTEM_START_MS + ANNOUNCE * 1000;
    AtomicLong wall = new AtomicLong(onset + offsetMs);
    svc.setVoteWallClock(wall::get);
    announceHeld(svc, 0x40, ANNOUNCE);
    svc.onVoteTick(ANNOUNCE + Math.floorDiv(offsetMs, 1000)); // the slot the instant falls in
    return svc.status().contains("votes cast=1");
  }

  /** (+) Live parameters at slot granularity: exactly the window bean voted by before. */
  @Test
  void liveParametersGiveTheSameSlotWindowAsBefore() {
    assertEquals(LeiosVoteTiming.DEFAULT, LIVE.voteTiming());
    for (long now = ANNOUNCE; now <= ANNOUNCE + 9; now++) {
      boolean before = now >= ANNOUNCE + 3 && now <= ANNOUNCE + 7; // the fixed w43 window
      assertEquals(before, castsAtSlot(LIVE, now), "slot announce+" + (now - ANNOUNCE));
    }
  }

  /**
   * (+/−) Live parameters on the wall clock: open AT onset+3 s, deadline AT onset+7 s inclusive.
   */
  @Test
  void liveParametersOnTheWallClockFollowUpstreamsInstants() {
    assertEquals(false, castsAtOffset(LIVE, null, 2_999), "inside the equivocation wait");
    assertTrue(castsAtOffset(LIVE, null, 3_000), "the vote timer fires at voteAt");
    assertTrue(castsAtOffset(LIVE, null, 7_000), "now == deadline is still in time");
    assertEquals(false, castsAtOffset(LIVE, null, 7_001), "now > deadline is TooLate");
    assertEquals(
        false, castsAtOffset(LIVE, null, 7_500), "inside slot announce+7, past onset+7 s: late");
  }

  /** (−) F6, key 41 = 3800 ms: slot announce+7 (which the old window allowed) is too late. */
  @Test
  void aVotePeriodOf3800MsClosesAtOnsetPlus6800() {
    assertTrue(castsAtSlot(F6, ANNOUNCE + 6));
    assertEquals(false, castsAtSlot(F6, ANNOUNCE + 7), "the fixed window would still vote here");
    assertTrue(castsAtOffset(F6, null, 6_800));
    assertEquals(false, castsAtOffset(F6, null, 6_801));
  }

  /** (−) F7, key 41 = 1100 ms: the window ends at onset+4.1 s. */
  @Test
  void aVotePeriodOf1100MsClosesAtOnsetPlus4100() {
    assertTrue(castsAtSlot(F7, ANNOUNCE + 4));
    assertEquals(false, castsAtSlot(F7, ANNOUNCE + 5));
    assertTrue(castsAtOffset(F7, null, 4_100));
    assertEquals(false, castsAtOffset(F7, null, 4_101));
  }

  /** (−) A raised key 40 (1500 ms) delays the opening to onset+4.5 s: no early vote. */
  @Test
  void aRaisedAnnouncementPeriodNeverVotesBeforeTheEquivocationWait() {
    assertEquals(false, castsAtSlot(HDR15, ANNOUNCE + 3), "the fixed window would vote at +3");
    assertEquals(false, castsAtSlot(HDR15, ANNOUNCE + 4));
    assertTrue(castsAtSlot(HDR15, ANNOUNCE + 5));
    assertTrue(castsAtSlot(HDR15, ANNOUNCE + 8));
    assertEquals(false, castsAtSlot(HDR15, ANNOUNCE + 9));
    assertEquals(false, castsAtOffset(HDR15, null, 4_499));
    assertTrue(castsAtOffset(HDR15, null, 4_500));
  }

  /** (+) The override pins the window against the governed one: F7 voted by 3 s + 4 s. */
  @Test
  void theOverridePinsTheWindow() {
    LeiosVoteWindowWatch pinned =
        new LeiosVoteWindowWatch(OptionalLong.of(3_000), OptionalLong.of(4_000));
    assertTrue(castsAtOffset(F7, pinned, 6_000), "pinned window: still open at onset+6 s");
    assertEquals(false, castsAtOffset(F7, null, 6_000), "governed F7: closed at onset+4.1 s");
  }

  /** (−) An override cannot open the window before 3·key40. */
  @Test
  void theOverrideCannotOpenEarly() {
    LeiosVoteWindowWatch early =
        new LeiosVoteWindowWatch(OptionalLong.of(1_000), OptionalLong.empty());
    assertEquals(false, castsAtOffset(LIVE, early, 2_000));
    assertTrue(castsAtOffset(LIVE, early, 3_000));
  }

  /**
   * (+/−) The parameters change at an epoch boundary (F7 from epoch 1), and the EB is announced by
   * the first block of epoch 1. Upstream reads the timing from the tip ledger when the closure
   * arrives: a closure that arrived while the tip was still the last block of epoch 0 keeps epoch
   * 0's 3 s + 4 s; one that arrived with the tip in epoch 1 takes F7's 3 s + 1.1 s.
   */
  @Test
  void theAcquisitionReadsTheTipsParametersAtAcquireTime() {
    LongFunction<LeiosParams> schedule = epoch -> epoch >= 1 ? F7 : LIVE;
    long announce = EPOCH; // the first slot of epoch 1

    LeiosProducerService early = service(LIVE, schedule);
    early.setSelectedTipSlotSupplier(() -> EPOCH - 1); // the tip is epoch 0's last block
    byte[] rbEarly = announceHeld(early, 0x50, announce);
    LeiosProducerService.RbContext ctxEarly = early.contextFor(rbEarly);
    assertEquals(LIVE.voteTiming(), early.voteTimingFor(ctxEarly));
    assertEquals(announce + 7, early.voteDeadlineSlot(ctxEarly));

    // The E35 tracker reads the same per-EB (acquisition-pinned) deadline, not the announcing
    // epoch's F7 one (announce+4).
    assertEquals(announce + 7, early.ebAdaptiveWindow().deadlineSlot(announce));

    LeiosProducerService late = service(LIVE, schedule);
    late.setSelectedTipSlotSupplier(() -> EPOCH); // the tip is already in epoch 1
    byte[] rbLate = announceHeld(late, 0x60, announce);
    LeiosProducerService.RbContext ctxLate = late.contextFor(rbLate);
    assertEquals(F7.voteTiming(), late.voteTimingFor(ctxLate));
    assertEquals(announce + 4, late.voteDeadlineSlot(ctxLate));
  }

  /**
   * (−) Seating with the previous epoch's committee size keeps the governed periods in ms: key 41 =
   * 3800 ms must not come back as the 4000 ms its rounded slot count implies.
   */
  @Test
  void seatingParametersKeepTheVotePeriodInMilliseconds() {
    LeiosParams inForce = F6;
    LeiosParams captured =
        LeiosParams.fromDijkstraGenesis(
            1000, 3800, 6800, 400, 3, 4, 308_000, 2_000_000, 90_112, 1000);
    LeiosParams seating = LeiosProducerService.seatingParamsFor(inForce, captured);
    assertEquals(400, seating.committeeSize(), "the captured size seats the committee");
    assertEquals(new LeiosVoteTiming(3_000, 3_800), seating.voteTiming());
    assertEquals(inForce.voteDeadlineSlot(ANNOUNCE), seating.voteDeadlineSlot(ANNOUNCE));
  }

  /** (+) Before its closure arrives an EB is judged by the announcing epoch's parameters. */
  @Test
  void beforeAcquisitionTheAnnouncingEpochsTimingApplies() {
    LongFunction<LeiosParams> schedule = epoch -> epoch >= 1 ? F7 : LIVE;
    LeiosProducerService svc = service(LIVE, schedule);
    svc.setSelectedTipSlotSupplier(() -> EPOCH - 1);
    byte[] rbHash = bytes(32, 0x70);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(bytes(32, 0x71), 3)));
    svc.onRbAnnouncement(rbHash, EPOCH, eb.id()); // no closure
    LeiosProducerService.RbContext ctx = svc.contextFor(rbHash);
    assertEquals(F7.voteTiming(), svc.voteTimingFor(ctx));
    // The closure now arrives while the tip is still in epoch 0: the acquisition pins epoch 0's.
    svc.sink().ebFetched(eb, List.of());
    assertEquals(LIVE.voteTiming(), svc.voteTimingFor(ctx));
    svc.setSelectedTipSlotSupplier(() -> EPOCH + 5); // a later tip does not move it again
    assertEquals(LIVE.voteTiming(), svc.voteTimingFor(ctx));
  }
}
