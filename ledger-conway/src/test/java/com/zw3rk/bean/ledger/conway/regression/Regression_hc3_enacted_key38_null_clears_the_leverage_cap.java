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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC3: an enacted {@code {38: null}} clears the CIP-50 pledge-leverage cap on σ's live path.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, the same at {@code 505fa722} and {@code
 * 9df9f98c}): the {@code PParamsUpdate} field setter wraps every key on the wire in {@code SJust}
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:295-298}), and key 38 decodes
 * as {@code MaxPledgeLeverage <$> decodeNullStrictMaybe decCBOR} ({@code :376-377}), so a null is
 * {@code SJust (MaxPledgeLeverage SNothing)}: present, and distinct from an absent key. {@code
 * dijkstraApplyPPUpdates} applies it ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * PParams.hs:298}, {@code ppApplyUpdate}), and {@code maxPool'} then drops the cap ({@code
 * State/SnapShots.hs:134}, {@code SNothing} leaves σ' uncapped). Before the fix the grammar
 * consumed the null and told the sink nothing, so σ kept capping at the old ratio.
 */
final class Regression_hc3_enacted_key38_null_clears_the_leverage_cap {

  private static final RewardParams CAPPED =
      new RewardParams(
          Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 500, Ratio.ZERO, Ratio.of(2, 1));

  private static CborWriter ratio(CborWriter w, long n, long d) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  private static LedgerState sigma(RewardParams seed) {
    LedgerState s = new LedgerState();
    s.seedRewardParams(seed);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    return s;
  }

  private static byte[] key38Null() {
    return new CborWriter().writeMapHeader(1).writeUInt(38).writeNull().toByteArray();
  }

  /** (-) The null is an explicit clear: it touches the reward params and overlays to no cap. */
  @Test
  void theDecodedNullIsAClearNotAnAbsentKey() {
    EnactedParamUpdate fields = EnactedParamUpdate.decode(key38Null());
    assertTrue(fields.touchesRewardParams(), "a present key 38 is an update (SJust)");
    RewardParams overlaid = fields.overlay(CAPPED);
    assertNull(overlaid.maxPledgeLeverage(), "SJust (MaxPledgeLeverage SNothing) clears the cap");
    assertEquals(CAPPED.rho(), overlaid.rho());
    assertEquals(CAPPED.nOpt(), overlaid.nOpt());
  }

  /** (-) On σ's live path the enacted null stages the uncapped parameters for the epoch. */
  @Test
  void anEnactedNullStagesTheUncappedParametersAndRollsBack() {
    LedgerState s = sigma(CAPPED);
    s.beginBlock(point(1));
    s.commitBlock();
    s.beginBlock(point(2));
    s.applyEnactedParameterUpdates(7, List.of(key38Null()));
    s.commitBlock();
    RewardParams staged = s.snapshot().stagedRewardParams().get(7L);
    assertTrue(staged != null, "the clear is staged for the epoch it enters");
    assertNull(staged.maxPledgeLeverage());
    assertEquals(CAPPED.a0(), staged.a0());

    s.rollbackTo(point(1));
    assertEquals(Map.of(), s.snapshot().stagedRewardParams(), "unstaged with the block");
  }

  /** (+) A later ratio after the clear sets the cap again; the last update wins, in order. */
  @Test
  void aRatioAfterTheClearSetsTheCapAgain() {
    LedgerState s = sigma(CAPPED);
    s.beginBlock(point(1));
    byte[] three = ratio(new CborWriter().writeMapHeader(1).writeUInt(38), 3, 1).toByteArray();
    s.applyEnactedParameterUpdates(7, List.of(key38Null(), three));
    s.commitBlock();
    assertEquals(Ratio.of(3, 1), s.snapshot().stagedRewardParams().get(7L).maxPledgeLeverage());
  }

  /** (+) An update without key 38 keeps the cap; a null on an uncapped σ stages nothing. */
  @Test
  void anAbsentKeyKeepsTheCapAndAClearOfNoCapIsANoOp() {
    EnactedParamUpdate rhoOnly =
        EnactedParamUpdate.decode(
            ratio(new CborWriter().writeMapHeader(1).writeUInt(10), 1, 100).toByteArray());
    assertEquals(Ratio.of(2, 1), rhoOnly.overlay(CAPPED).maxPledgeLeverage());

    RewardParams uncapped =
        new RewardParams(CAPPED.rho(), CAPPED.tau(), CAPPED.a0(), CAPPED.nOpt(), Ratio.ZERO, null);
    LedgerState s = sigma(uncapped);
    s.beginBlock(point(1));
    s.applyEnactedParameterUpdates(7, List.of(key38Null()));
    s.commitBlock();
    assertFalse(s.snapshot().stagedRewardParams().containsKey(7L), "nothing changed");
  }
}
