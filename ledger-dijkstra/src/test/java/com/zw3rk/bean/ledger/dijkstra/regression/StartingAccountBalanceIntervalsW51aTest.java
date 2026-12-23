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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #6382 (cardano-node 11.3.0 / {@link LeiosPrototype#W51A}): a top-level transaction running a
 * PlutusV1, V2 or V3 script is refused when its {@code starting_account_balance_intervals} field is
 * non-empty — {@code StartingAccountBalanceIntervalsNotSupported} from {@code
 * guardDijkstraFeaturesForPlutusV1toV3}. PlutusV4 contexts never reach that guard (they see the
 * field), an absent or empty field refuses nothing at any generation, and below W51A the rc-2026w51
 * pin's guard has no starting-intervals check at all.
 *
 * <p>{@link DijkstraPhase2#legacyRefusal(DijkstraTransaction)} is the guard's whole verdict — it is
 * consulted only on the V1/V2/V3 argument path — so the matrix is pinned here at the guard, plus
 * the summand renumbering the new constructor caused (22 inserted; guard/required/script-hash tags
 * shift to 23/24/25 under W51A).
 */
final class StartingAccountBalanceIntervalsW51aTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A reward account: header byte {@code 0xE1} (key-hash credential) over a filled hash. */
  private static final byte[] ACCOUNT;

  static {
    ACCOUNT = filled(29, 0xA1);
    ACCOUNT[0] = (byte) 0xE1;
  }

  /**
   * A non-empty starting-intervals map: {@code {account => exact 0}} (a freshly registered
   * account).
   */
  private static byte[] nonEmptyStartingIntervals() {
    return new CborWriter().writeMapHeader(1).writeBytes(ACCOUNT).writeUInt(0).toByteArray();
  }

  /** A minimal top body with the given starting-intervals raw field under {@code prototype}. */
  private static DijkstraTransaction top(Optional<byte[]> starting, LeiosPrototype prototype) {
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            0,
            0L,
            List.of(),
            List.of(),
            List.of(),
            false,
            Governance.TxGovernance.EMPTY,
            false,
            List.of());
    return new DijkstraTransaction(
        filled(32, 0x99),
        tx,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        starting,
        prototype);
  }

  /** (−) W51A + non-empty starting intervals reaches the new refusal, in guard order. */
  @Test
  void w51aRefusesNonEmptyStartingIntervalsForLegacyPlutus() {
    Optional<DijkstraPhase2.LegacyRefusal> refusal =
        DijkstraPhase2.legacyRefusal(
            top(Optional.of(nonEmptyStartingIntervals()), LeiosPrototype.W51A));
    assertEquals(
        Optional.of(DijkstraPhase2.LegacyRefusal.STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED),
        refusal);
    assertEquals(
        "StartingAccountBalanceIntervalsNotSupported", refusal.orElseThrow().upstreamName());
  }

  /** (−) W51: the rc-2026w51 guard has no starting-intervals check — the same body passes it. */
  @Test
  void w51DoesNotRefuseStartingIntervals() {
    assertEquals(
        Optional.empty(),
        DijkstraPhase2.legacyRefusal(
            top(Optional.of(nonEmptyStartingIntervals()), LeiosPrototype.W51)));
    assertEquals(
        Optional.empty(),
        DijkstraPhase2.legacyRefusal(
            top(Optional.of(nonEmptyStartingIntervals()), LeiosPrototype.W49)));
  }

  /**
   * (+) Absent starting intervals refuse nothing, at W51A or below. (A present-but-empty map never
   * reaches the guard: bean's interval decoder refuses an empty map structurally, as upstream's
   * {@code nonempty_omap} grammar does.)
   */
  @Test
  void absentStartingIntervalsPass() {
    assertEquals(
        Optional.empty(), DijkstraPhase2.legacyRefusal(top(Optional.empty(), LeiosPrototype.W51A)));
    assertEquals(
        Optional.empty(), DijkstraPhase2.legacyRefusal(top(Optional.empty(), LeiosPrototype.W51)));
  }

  /**
   * The summand renumbering (#6382): from W51A the starting-intervals refusal is tag 22 and the
   * following constructors shift by one (guard script hashes 23, required top-level guards 24);
   * below it the rc-2026w51 tags stand.
   */
  @Test
  void theW51aTagsShiftByOneFrom22() {
    assertEquals(
        22,
        DijkstraPhase2.LegacyRefusal.STARTING_ACCOUNT_BALANCE_INTERVALS_NOT_SUPPORTED
            .dijkstraTagFor(LeiosPrototype.W51A));
    assertEquals(
        23,
        DijkstraPhase2.LegacyRefusal.GUARD_SCRIPT_HASHES_NOT_SUPPORTED.dijkstraTagFor(
            LeiosPrototype.W51A));
    assertEquals(
        24,
        DijkstraPhase2.LegacyRefusal.REQUIRED_TOP_LEVEL_GUARDS_NOT_SUPPORTED.dijkstraTagFor(
            LeiosPrototype.W51A));
    assertEquals(
        22,
        DijkstraPhase2.LegacyRefusal.GUARD_SCRIPT_HASHES_NOT_SUPPORTED.dijkstraTagFor(
            LeiosPrototype.W51),
        "the rc-2026w51 pin keeps its tags");
    assertEquals(
        20,
        DijkstraPhase2.LegacyRefusal.DIRECT_DEPOSITS_NOT_SUPPORTED.dijkstraTagFor(
            LeiosPrototype.W51A),
        "tags below 22 do not move");
    assertTrue(
        LeiosPrototype.W51A.refusesStartingAccountBalanceIntervalsForLegacyPlutus()
            && !LeiosPrototype.W51.refusesStartingAccountBalanceIntervalsForLegacyPlutus());
  }
}
