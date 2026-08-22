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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The Leios quorum denominator is the <b>ledger's</b> total active stake, never the sum of the pools
 * the distribution happens to list.
 *
 * <p><b>The gap.</b> {@code StakeSnapshots.distributionOf} sums {@code totalActiveStake} over EVERY
 * pool in the frozen snapshot ({@code StakeSnapshots.java:135}) and only <em>then</em> drops the
 * pools that hold no VRF key at the freeze ({@code :141}, {@code if (vrf == null) continue;}). So
 * Σ(listed stake) is strictly LESS than the published total whenever any pool was filtered out —
 * which is the ordinary production shape, not a corner case.
 *
 * <p><b>Why the direction is the dangerous one.</b> {@code buildW32CommitteeState} rebuilt the
 * denominator by summing the pools it was handed, so bean's denominator came out too SMALL. A small
 * denominator INFLATES bean's signed-stake fraction: {@link
 * com.zw3rk.bean.consensus.leios.LeiosVoteTally} divides by {@code
 * LeiosCommittee.totalActiveStake()} for an exact τ = 3/4 comparison, so bean judges a quorum
 * reached where the network judges it not, assembles a certificate on that basis, and every peer
 * rejects the block that carries it. Signed 300 is ≥ 3/4 of 399 and is NOT ≥ 3/4 of 401.
 *
 * <p>The fixtures below are that production shape: two listed pools summing to 399 against a ledger
 * total of 401. A fixture whose listed stakes happen to sum to the total cannot tell the two rules
 * apart — which is exactly why this defect survived an earlier denominator regression.
 */
final class Regression_leios_quorum_denominator_is_the_ledger_total {

  /** The respin params the live magic-164 path uses: vote window [announce+3, announce+7], τ=3/4. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** The ledger's published total: 2 lovelace sit in pools that were filtered out of the list. */
  private static final long LEDGER_TOTAL = 401;

  /** Σ over the pools that survived into the distribution. */
  private static final long LISTED_SUM = 399;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i + 1);
    }
    return b;
  }

  private static final byte[] P0 = pool(0);
  private static final byte[] P1 = pool(1);

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /**
   * The pools that survived the ledger's filter: P1 (300) and P0 (99), Σ = 399 against a published
   * total of 401. Both are seated — σ_P1 = .748 alone does not reach σ_c = 99/100, so the
   * truncation takes P0 too.
   */
  private static List<PoolStake> listed() {
    return List.of(new PoolStake(P0, 99), new PoolStake(P1, 300));
  }

  private static LeiosProducerService serviceFromFilteredDistribution() {
    return LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(listed(), LEDGER_TOTAL),
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /**
   * (-) THE DEFECT. The committee's quorum denominator must be the number the ledger published, not
   * Σ(listed stake).
   *
   * <p>Observed through {@link LeiosProducerService#committeeTotalActiveStake()} because the
   * denominator is not recoverable from the seat table: it counts stake in pools that hold no seat.
   */
  @Test
  @DisplayName("(-) the quorum denominator is the ledger total, not the sum of the listed pools")
  void theQuorumDenominatorIsTheLedgerTotal() {
    LeiosProducerService svc = serviceFromFilteredDistribution();
    assertEquals(2, svc.committeeSize(), "precondition: both listed pools are seated");
    assertEquals(
        LEDGER_TOTAL,
        svc.committeeTotalActiveStake(),
        "τ is a fraction of the LEDGER's total active stake; summing the pools the distribution"
            + " happens to list understates it by whatever the ledger filtered out");
  }

  /**
   * (-) The consensus consequence, at the exact boundary: with the inflated (summed) denominator
   * bean certifies what the network rejects.
   *
   * <p>P1's 300 clears τ = 3/4 of 399 and does NOT clear 3/4 of 401. Same votes, same seats — only
   * the denominator decides, and getting it wrong costs the whole block that carries the
   * certificate.
   */
  @Test
  @DisplayName("(-) an inflated denominator certifies a quorum the network does not see")
  void anInflatedDenominatorCertifiesWhatTheNetworkRejects() {
    LeiosProducerService.CommitteeState state =
        LeiosProducerService.buildCommitteeState(
                0,
                LeiosTestStake.keyed(listed(), LEDGER_TOTAL),
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0))
            .orElseThrow();
    // Seats run DESCENDING σ, so P1 (300) is seat 0 and P0 (99) is seat 1.
    assertEquals(
        java.util.HexFormat.of().formatHex(P1),
        java.util.HexFormat.of().formatHex(state.committee().members().get(0).poolId()),
        "precondition: the 300-stake pool holds seat 0");
    assertFalse(
        state.committee().reachesQuorum(List.of(0), 3, 4),
        "300 of the ledger's 401 is BELOW τ=3/4 — it only clears the quorum against the summed 399,"
            + " which is the fabricated denominator this regression exists to prevent");
  }

  /**
   * (+) The seated pools' cumulative stake is a different quantity and stays what it was: Σ over the
   * SEATED members. Only the denominator moves — this pins that the fix did not smuggle the ledger
   * total into the numerator side as well.
   */
  @Test
  @DisplayName("(+) the seated stake is still the seated pools' own sum")
  void theSeatedStakeIsStillTheSeatedPoolsSum() {
    LeiosProducerService svc = serviceFromFilteredDistribution();
    assertEquals(
        LISTED_SUM,
        svc.committeeStake(),
        "committeeStake is Σ over the SEATED pools — the ledger total belongs to the denominator");
  }

  /**
   * (+) The degenerate fixture shape — nothing filtered out, so Σ(listed) == the ledger total — is
   * unchanged. This is the shape the earlier denominator regression used, and it is why that
   * regression could not see the defect: both rules agree here.
   */
  @Test
  @DisplayName("(+) with nothing filtered out, the summed and published totals agree")
  void anUnfilteredDistributionIsUnchanged() {
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300))),
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0),
                PARAMS,
                emptyMempool(),
                new LeiosProducerStore())
            .orElseThrow();
    assertEquals(400, svc.committeeTotalActiveStake(), "Σ(listed) == the ledger total here");
    assertEquals(400, svc.committeeStake(), "and every pool is seated");
  }
}
