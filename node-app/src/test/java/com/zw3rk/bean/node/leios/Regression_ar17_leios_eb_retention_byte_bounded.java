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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (BEAN-AR-20260818-17) — EB closure retention must be bounded in <b>bytes</b>, not only
 * in entries.
 *
 * <p>{@code BEAN-AR-20260818-08} closed the honest leak by capping {@code ebTxsByHash} at {@link
 * LeiosProducerService#EB_RETENTION} entries. A count bound is not a memory bound when the counted
 * thing is unbounded in size: each entry is a whole peer-supplied EB closure, so 1024 × (per-message
 * mux ceiling) is orders of magnitude above the producers' {@code -Xmx3g}, and every input on the
 * CIP-wire follow path is remote. The per-entry amplifier survived the count fix.
 *
 * <p>These tests assert the byte budget from both ends: the bounded map itself (eviction order,
 * newest-survives, the oversized-single-entry edge) and the live producer service under a flood of
 * large closures.
 */
final class Regression_ar17_leios_eb_retention_byte_bounded {

  // The same shape Regression_ar08 uses; σ_c = 2/4, τ = 3/4.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** One fat closure — well under the count bound, so only the byte budget can evict it. */
  private static final int CLOSURE_BYTES = 12 << 20;

  /** Enough rounds to feed comfortably more than the whole budget. */
  private static final int ROUNDS =
      (int) (LeiosProducerService.EB_RETENTION_BYTES / CLOSURE_BYTES) + 6;

  @Test
  void theProducerRetainsBoundedClosureBytesUnderAFloodOfFatClosures() {
    LeiosProducerService svc = service();
    LeiosFollowSink sink = svc.sink();

    for (int round = 0; round < ROUNDS; round++) {
      EndorserBlock eb = ebForRound(round);
      sink.announced(new LeiosAnnounce.BlockAnnouncement(round, eb.id(), 0));
      sink.ebFetched(eb, List.of(new byte[CLOSURE_BYTES]));
      assertTrue(
          svc.retainedEbClosureBytes() <= LeiosProducerService.EB_RETENTION_BYTES,
          "round "
              + round
              + ": retained closure bytes must stay within the budget, was "
              + svc.retainedEbClosureBytes());
    }

    assertTrue(
        svc.retainedEbClosures() < LeiosProducerService.EB_RETENTION,
        "the byte budget — not the count bound — is what evicted here: retained "
            + svc.retainedEbClosures()
            + " of a "
            + LeiosProducerService.EB_RETENTION
            + " entry bound");
    assertTrue(
        svc.retainedEbClosureBytes()
            > LeiosProducerService.EB_RETENTION_BYTES - 2L * CLOSURE_BYTES,
        "the budget is USED, not merely respected — eviction must not be premature, it was "
            + svc.retainedEbClosureBytes());
    assertTrue(
        svc.ebTxsFor(ROUNDS - 1, ebForRound(ROUNDS - 1).id()).isPresent(),
        "eviction is oldest-first: the newest closure — the one a CertRB is about to need — survives");
    assertTrue(
        svc.ebTxsForEbHash(ebForRound(0).id()).isEmpty(), "the oldest closure has been evicted");
  }

  @Test
  void theBoundedMapEvictsOldestFirstOnTheByteBudget() {
    LeiosProducerService.BoundedEbMap<byte[]> map =
        new LeiosProducerService.BoundedEbMap<>(v -> v.length, 1_000);

    map.put("a", new byte[400]);
    map.put("b", new byte[400]);
    assertEquals(800, map.bytes(), "under budget: nothing evicted");
    assertEquals(2, map.size());

    map.put("c", new byte[400]);

    assertEquals(800, map.bytes(), "the budget is enforced by evicting, not by refusing the put");
    assertEquals(2, map.size());
    assertTrue(map.containsKey("c") && map.containsKey("b"), "the two newest survive");
    assertFalse(map.containsKey("a"), "the oldest is the one evicted");
  }

  @Test
  void aRepeatPutIsWeighedOnceAndRefreshesRecency() {
    LeiosProducerService.BoundedEbMap<byte[]> map =
        new LeiosProducerService.BoundedEbMap<>(v -> v.length, 1_000);

    map.put("a", new byte[300]);
    map.put("a", new byte[300]);

    assertEquals(300, map.bytes(), "re-putting a key replaces its weight rather than adding to it");
    assertEquals(1, map.size());
  }

  @Test
  void aSingleClosureLargerThanTheWholeBudgetIsRetainedAloneRatherThanDropped() {
    LeiosProducerService.BoundedEbMap<byte[]> map =
        new LeiosProducerService.BoundedEbMap<>(v -> v.length, 1_000);

    map.put("small", new byte[100]);
    map.put("huge", new byte[5_000]);

    assertEquals(1, map.size(), "the over-budget entry evicts the rest");
    assertTrue(
        map.containsKey("huge"),
        "but it is itself retained — the budget never means 'keep nothing', which would turn a"
            + " memory bound into a permanent body-only fold");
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
}
