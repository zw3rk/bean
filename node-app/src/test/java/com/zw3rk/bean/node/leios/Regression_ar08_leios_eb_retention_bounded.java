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
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (BEAN-AR-20260818-08): the producer's EB retention maps — {@code announceSlotByEbHash}
 * and {@code ebTxsByHash} — must stay <b>bounded</b> under unbounded remote-driven input.
 *
 * <p><b>The defect.</b> Both were process-lifetime {@code ConcurrentHashMap}s with <em>zero</em>
 * removal sites. Every peer announcement minted a permanent (EB hash → slot) entry and every fetched
 * EB a permanent (EB hash → full referenced-tx-body list) entry. Honest traffic leaked one entry per
 * adopted RB forever; on the CIP fetch path each entry carries the EB's whole tx closure, so an
 * always-on producer at ~1 EB/s exhausts {@code -Xmx3g} in days. A hostile peer accelerates it to
 * hours: distinct 32-byte hashes are free to mint.
 *
 * <p><b>Why a slot-age prune is not the fix.</b> The sibling {@code byRbHash} prune keys off {@code
 * announceSlot}, which on these two maps is <em>peer-declared</em> ({@code
 * LeiosAnnounce.BlockAnnouncement.slot}). A far-future slot would make a slot-age prune never evict,
 * so the bound must be by <b>count</b> — the shape {@code LeiosDualLedgerState}'s {@code
 * CERTIFIED_EB_RETENTION} already uses for the EB resolution index: insertion-ordered, oldest-first
 * eviction, a constant far above the CIP-0164 vote window.
 *
 * <p>These tests assert boundedness <em>across many rounds</em> (the size stops growing and stays
 * equal at successive checkpoints), never merely that some observed size is "small" — an unbounded
 * map is small too, early on.
 */
final class Regression_ar08_leios_eb_retention_bounded {

  // The same shape LeiosProducerServiceEbCaptureTest uses; σ_c = 2/4, τ = 3/4.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** Rounds well past the retention bound, so an unbounded map is unmistakably unbounded. */
  private static final int ROUNDS = 4 * LeiosProducerService.EB_RETENTION;

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A distinct EB per round: the tx-ref hash carries the round, so {@code eb.id()} is unique. */
  private static EndorserBlock ebForRound(int round) {
    byte[] ref = new byte[32];
    ref[0] = (byte) round;
    ref[1] = (byte) (round >> 8);
    ref[2] = (byte) (round >> 16);
    ref[3] = (byte) (round >> 24);
    return new EndorserBlock(List.of(new EndorserBlock.TxRef(ref, 120)));
  }

  private static LeiosProducerService service() {
    byte[] poolId = fill(28, 0xA1);
    Mempool mempool = new Mempool(Map.of(), null, -1, 1 << 20); // empty tip; we never forge here
    return LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(poolId, 1000))),
                  LeiosTestStake.operators(List.of(poolId)),
                  List.of(poolId),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
        .orElseThrow();
  }

  private static void assertBounded(LeiosProducerService svc, String when) {
    assertTrue(
        svc.retainedEbAnnounceSlots() <= LeiosProducerService.EB_RETENTION,
        when
            + ": announceSlotByEbHash must stay within the retention bound, was "
            + svc.retainedEbAnnounceSlots());
    assertTrue(
        svc.retainedEbClosures() <= LeiosProducerService.EB_RETENTION,
        when
            + ": ebTxsByHash must stay within the retention bound, was "
            + svc.retainedEbClosures());
  }

  /**
   * Honest traffic: one announcement + one fetch per round, monotone slots. Both maps must stop
   * growing at the bound and stay there for the rest of the run — the size at the halfway checkpoint
   * and at the end are the SAME number, which is what "bounded" means and what an accumulating map
   * can never satisfy.
   */
  @Test
  void bothRetentionMapsStopGrowingAtTheBoundAndStayThere() {
    LeiosProducerService svc = service();
    LeiosFollowSink sink = svc.sink();

    int atBound = -1;
    int halfway = -1;
    for (int round = 0; round < ROUNDS; round++) {
      EndorserBlock eb = ebForRound(round);
      sink.announced(new LeiosAnnounce.BlockAnnouncement(round, eb.id(), 0));
      sink.ebFetched(eb, List.of(fill(48, round & 0x7F)));
      if (round == LeiosProducerService.EB_RETENTION) {
        atBound = svc.retainedEbClosures();
      }
      if (round == ROUNDS / 2) {
        halfway = svc.retainedEbClosures();
      }
      assertBounded(svc, "round " + round);
    }
    assertEquals(
        halfway,
        svc.retainedEbClosures(),
        "the closure map must be the same size at the halfway checkpoint and at the end");
    assertEquals(
        LeiosProducerService.EB_RETENTION,
        atBound,
        "retention is fully occupied once the bound is reached — the eviction is not premature");
    assertEquals(
        LeiosProducerService.EB_RETENTION,
        svc.retainedEbAnnounceSlots(),
        "the announce-slot map settles at exactly the retention bound");
  }

  /**
   * A hostile peer declaring far-future announce slots — the input a slot-age prune can never evict
   * — still cannot grow either map past the bound.
   */
  @Test
  void aHostilePeerCannotMintPermanentEntriesWithFarFutureSlots() {
    LeiosProducerService svc = service();
    LeiosFollowSink sink = svc.sink();

    for (int round = 0; round < ROUNDS; round++) {
      EndorserBlock eb = ebForRound(round);
      // Peer-declared slot, arbitrarily far in the future: no age-based policy will ever expire it.
      sink.announced(new LeiosAnnounce.BlockAnnouncement(Long.MAX_VALUE - round, eb.id(), 0));
      sink.ebFetched(eb, List.of(fill(64, round & 0x7F)));
      assertBounded(svc, "hostile round " + round);
    }
    assertEquals(
        LeiosProducerService.EB_RETENTION,
        svc.retainedEbClosures(),
        "a hostile flood settles at the bound rather than accumulating");
  }

  /**
   * Retention must not break the fold: after a long churn the most recent EB's closure is still
   * resolvable by (announce slot, hash) — eviction is oldest-first, never newest-first.
   */
  @Test
  void theNewestClosureSurvivesTheChurn() {
    LeiosProducerService svc = service();
    LeiosFollowSink sink = svc.sink();

    for (int round = 0; round < ROUNDS; round++) {
      EndorserBlock eb = ebForRound(round);
      sink.announced(new LeiosAnnounce.BlockAnnouncement(round, eb.id(), 0));
      sink.ebFetched(eb, List.of(fill(48, round & 0x7F)));
    }
    EndorserBlock newest = ebForRound(ROUNDS - 1);
    assertTrue(
        svc.ebTxsFor(ROUNDS - 1, newest.id()).isPresent(),
        "the newest EB's closure must still resolve for its CertRB");
    EndorserBlock oldest = ebForRound(0);
    assertTrue(
        svc.ebTxsForEbHash(oldest.id()).isEmpty(),
        "the oldest EB, far outside retention, has been evicted");
  }
}
