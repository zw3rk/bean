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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * OCERT-BASELINE: an issuer with no recorded op-cert counter, on a seed map not declared complete
 * (a snapshot-less boot). Upstream (PolyPraos.hs@d6856cd1:1072-1079, 1090-1097) bounds a staked
 * issuer to {@code n ∈ {0, 1}} and refuses an unstaked one. Default off: counted and admitted; on:
 * refused. No distribution: admitted and counted undecidable in both modes. The complete-baseline
 * path and the fast-forward path keep their behaviour.
 */
final class Regression_ocert_baseline_first_seen {

  private static final byte[] STAKED = filled(28, 0xA1);
  private static final byte[] UNSTAKED = filled(28, 0xB2);
  private static final String STAKED_HEX = HexFormat.of().formatHex(STAKED);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final PeerHeaderValidator.HeaderCrypto ACCEPT = (r, n, s, l, k) -> true;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot, byte[] issuer, long opcert) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        issuer,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) slot, (byte) opcert, issuer[0]});
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(filled(32, 1)),
        new Nonce(filled(32, 2)),
        new Nonce(filled(32, 3)),
        new Nonce(filled(32, 4)),
        new Nonce(filled(32, 5)));
  }

  private static PoolDistribution.PoolStake stakeOf(byte[] pool) {
    return new PoolDistribution.PoolStake(pool, new byte[32], 1, 100, 1);
  }

  /**
   * Seed epoch 0, no recorded counters. Leadership OFF so an unstaked issuer is judged by the
   * op-cert rule alone (C26's VRFKeyUnknown is a separate refusal under ENFORCE).
   *
   * @param snapshotEpoch 0 puts the snapshot map {STAKED} in force for epoch 0; -1 leaves no
   *     distribution unless a live source is wired
   */
  private static PeerHeaderValidator validator(long snapshotEpoch) {
    return new PeerHeaderValidator(
        nonces(),
        0L,
        Map.of(),
        snapshotEpoch,
        Map.of(STAKED_HEX, stakeOf(STAKED)),
        TEN_SLOT_EPOCHS,
        2L,
        ACCEPT,
        100,
        PeerHeaderValidator.LeadershipMode.OFF,
        Ratio.of(1, 20));
  }

  /** A distribution in force: the snapshot map in the snapshot epoch (settled, no live source). */
  private static PeerHeaderValidator withDistribution() {
    return validator(0L);
  }

  /** No stake distribution answers for epoch 0. */
  private static PeerHeaderValidator withoutDistribution() {
    return validator(-1L);
  }

  /**
   * A live distribution holding only STAKED, answering every epoch, settled up to {@code frontier}.
   */
  private static PoolDistributionSource live(long frontier) {
    PoolDistribution pd = new PoolDistribution(List.of(stakeOf(STAKED)), 100);
    return new PoolDistributionSource() {
      @Override
      public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
        return Optional.of(pd);
      }

      @Override
      public long currentEpoch() {
        return 0L;
      }

      @Override
      public long leadershipSettledEpoch() {
        return frontier;
      }
    };
  }

  @AfterEach
  void restoreGate() {
    OcertBaselineGate.ENFORCE = false;
  }

  /** (-) the 12-08 case, gate off: staked, first counter 2 is admitted and counted. */
  @Test
  void stakedFirstCounterTwoIsCountedAndAdmittedWhenOff() {
    long before = OcertBaselineGate.wouldRejectCount();
    assertTrue(withDistribution().verify(header(5, STAKED, 2)));
    assertEquals(before + 1, OcertBaselineGate.wouldRejectCount());
  }

  /** (-) gate on: refused as upstream refuses it (CounterOverIncrementedOCERT 0 2). */
  @Test
  void stakedFirstCounterTwoIsRefusedWhenOn() {
    OcertBaselineGate.ENFORCE = true;
    long before = OcertBaselineGate.wouldRejectCount();
    PeerHeaderValidator v = withDistribution();
    assertFalse(v.verify(header(5, STAKED, 2)));
    assertEquals(before + 1, OcertBaselineGate.wouldRejectCount());
    // Not recorded: the honest successor still starts from the default baseline 0.
    assertTrue(v.verify(header(6, STAKED, 1)));
  }

  /** (-) word64: a first counter of 2^64-1 is above 1, not negative. */
  @Test
  void word64MaxFirstCounterIsRefusedWhenOn() {
    OcertBaselineGate.ENFORCE = true;
    assertFalse(withDistribution().verify(header(5, STAKED, -1L)));
  }

  /** (+) n = 0 and n = 1 pass in both modes and are not counted. */
  @Test
  void stakedFirstCounterZeroAndOnePassInBothModes() {
    long before = OcertBaselineGate.wouldRejectCount();
    long undecided = OcertBaselineGate.undecidableCount();
    assertTrue(withDistribution().verify(header(5, STAKED, 0)));
    assertTrue(withDistribution().verify(header(5, STAKED, 1)));
    OcertBaselineGate.ENFORCE = true;
    assertTrue(withDistribution().verify(header(5, STAKED, 0)));
    assertTrue(withDistribution().verify(header(5, STAKED, 1)));
    assertEquals(before, OcertBaselineGate.wouldRejectCount());
    assertEquals(undecided, OcertBaselineGate.undecidableCount());
  }

  /** (-) unstaked against a settled distribution: NoCounterForKeyHashOCERT, whatever n is. */
  @Test
  void unstakedFollowsUpstream() {
    long before = OcertBaselineGate.wouldRejectCount();
    assertTrue(withDistribution().verify(header(5, UNSTAKED, 0)));
    assertEquals(before + 1, OcertBaselineGate.wouldRejectCount());
    OcertBaselineGate.ENFORCE = true;
    assertFalse(withDistribution().verify(header(5, UNSTAKED, 0)));
    assertFalse(withDistribution().verify(header(5, UNSTAKED, 1)));
    assertFalse(withDistribution().verify(header(5, UNSTAKED, 2)));
    assertEquals(before + 4, OcertBaselineGate.wouldRejectCount());
  }

  /** (+) no distribution for the epoch: never refused, counted undecidable, in both modes. */
  @Test
  void noDistributionIsUndecidableAndAdmitted() {
    long before = OcertBaselineGate.wouldRejectCount();
    long undecided = OcertBaselineGate.undecidableCount();
    assertTrue(withoutDistribution().verify(header(5, STAKED, 2)));
    OcertBaselineGate.ENFORCE = true;
    assertTrue(withoutDistribution().verify(header(5, STAKED, 2)));
    assertTrue(withoutDistribution().verify(header(5, UNSTAKED, 0)));
    assertEquals(before, OcertBaselineGate.wouldRejectCount());
    assertEquals(undecided + 3, OcertBaselineGate.undecidableCount());
  }

  /**
   * (+/-) a live distribution beyond the settled frontier: absence there may be a re-frozen mark
   * (#149), so an unstaked n ∈ {0, 1} is undecidable; n = 2 is refused by both upstream arms.
   */
  @Test
  void unsettledAbsenceIsUndecidableButCounterTwoIsStillRefused() {
    OcertBaselineGate.ENFORCE = true;
    long undecided = OcertBaselineGate.undecidableCount();
    PeerHeaderValidator v = withoutDistribution();
    v.setLiveDistribution(live(-1L));
    assertTrue(v.verify(header(5, UNSTAKED, 0)));
    assertEquals(undecided + 1, OcertBaselineGate.undecidableCount());
    PeerHeaderValidator w = withoutDistribution();
    w.setLiveDistribution(live(-1L));
    assertFalse(w.verify(header(5, UNSTAKED, 2)));
    assertTrue(w.verify(header(5, STAKED, 1)));
    assertFalse(w.verify(header(6, UNSTAKED, 3)));
  }

  /** (+) the live distribution is the one judged: staked there, n = 2 refused when on. */
  @Test
  void liveDistributionDecidesStaked() {
    OcertBaselineGate.ENFORCE = true;
    PeerHeaderValidator v = withoutDistribution();
    v.setLiveDistribution(live(Long.MAX_VALUE));
    assertFalse(v.verify(header(5, STAKED, 2)));
    assertTrue(v.verify(header(5, STAKED, 1)));
  }

  /** Regression: the complete-baseline (HC11) path is unchanged and does not touch the gate. */
  @Test
  void completeBaselinePathIsUnchanged() {
    long before = OcertBaselineGate.wouldRejectCount();
    long undecided = OcertBaselineGate.undecidableCount();
    for (boolean enforce : new boolean[] {false, true}) {
      OcertBaselineGate.ENFORCE = enforce;
      PeerHeaderValidator v = withoutDistribution();
      v.setOcertBaselineComplete(true);
      assertFalse(v.verify(header(5, STAKED, 2)), "HC11 refuses n > 1 whatever the switch");
      assertTrue(v.verify(header(5, STAKED, 1)));
      PeerHeaderValidator w = withDistribution();
      w.setOcertBaselineComplete(true);
      // HC11 leaves issuer absence to the stake rule (C26), which leadership OFF does not assert.
      assertTrue(w.verify(header(5, UNSTAKED, 0)));
    }
    assertEquals(before, OcertBaselineGate.wouldRejectCount());
    assertEquals(undecided, OcertBaselineGate.undecidableCount());
  }

  /** Regression: a recorded counter is judged by CONS-5 alone; the gate is not consulted. */
  @Test
  void recordedCounterPathIsUnchanged() {
    OcertBaselineGate.ENFORCE = true;
    long before = OcertBaselineGate.wouldRejectCount();
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            nonces(),
            0L,
            Map.of(STAKED_HEX, 5L),
            0L,
            Map.of(STAKED_HEX, stakeOf(STAKED)),
            TEN_SLOT_EPOCHS,
            2L,
            ACCEPT,
            100,
            PeerHeaderValidator.LeadershipMode.OFF,
            Ratio.of(1, 20));
    assertTrue(v.verify(header(5, STAKED, 6)));
    assertFalse(v.verify(header(6, STAKED, 8)));
    assertEquals(before, OcertBaselineGate.wouldRejectCount());
  }

  /**
   * Fast-forward records stored headers unchecked, as before (never refused, even when on); a
   * would-be refusal there is counted separately.
   */
  @Test
  void fastForwardCountsButStillRecords() {
    OcertBaselineGate.ENFORCE = true;
    long ff = OcertBaselineGate.fastForwardWouldRejectCount();
    long before = OcertBaselineGate.wouldRejectCount();
    PeerHeaderValidator v = withDistribution();
    v.fastForwardThrough(List.of(header(3, STAKED, 2)));
    assertEquals(ff + 1, OcertBaselineGate.fastForwardWouldRejectCount());
    assertEquals(before, OcertBaselineGate.wouldRejectCount());
    // Recorded at 2: the next header is judged against m = 2 by CONS-5.
    assertTrue(v.verify(header(5, STAKED, 3)));
    v.fastForwardThrough(List.of(header(6, STAKED, 3)));
    assertEquals(ff + 1, OcertBaselineGate.fastForwardWouldRejectCount(), "only first-seen");
  }

  /** The pure verdict table. */
  @Test
  void judgeTable() {
    assertEquals(OcertBaselineGate.Verdict.PASS, OcertBaselineGate.judge(1, true, true, false));
    assertEquals(
        OcertBaselineGate.Verdict.COUNTER_OVER_INCREMENTED,
        OcertBaselineGate.judge(2, true, true, true));
    assertEquals(
        OcertBaselineGate.Verdict.COUNTER_OVER_INCREMENTED,
        OcertBaselineGate.judge(2, true, false, false));
    assertEquals(
        OcertBaselineGate.Verdict.NO_COUNTER_FOR_KEY_HASH,
        OcertBaselineGate.judge(0, true, false, true));
    assertEquals(
        OcertBaselineGate.Verdict.NO_COUNTER_FOR_KEY_HASH,
        OcertBaselineGate.judge(2, true, false, true));
    assertEquals(
        OcertBaselineGate.Verdict.UNDECIDABLE, OcertBaselineGate.judge(0, true, false, false));
    assertEquals(
        OcertBaselineGate.Verdict.UNDECIDABLE, OcertBaselineGate.judge(2, false, false, false));
  }
}
