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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * WS58 items 2 and 3, at the ledger: which keys of an enacted {@code protocol_param_update} σ
 * applies, and how. Keys per cardano-ledger {@code a8202cd7f3} {@code conway.cddl:661-692}: 8
 * {@code n_opt}, 9 pledge influence, 10 expansion rate, 11 treasury growth rate, 29 {@code
 * govActionLifetime}.
 */
final class Regression_ws58_enacted_param_updates_overlay_sigmas_own {

  private static final RewardParams SIGMAS_OWN =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 150);

  private static CborWriter ratio(CborWriter w, long n, long d) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
  }

  private static LedgerState sigma() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(SIGMAS_OWN);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    return s;
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  @Test
  void theDecoderReadsTheSigmaKeysAndSkipsTheRest() {
    CborWriter w = new CborWriter().writeMapHeader(7);
    w.writeUInt(8).writeUInt(300);
    ratio(w.writeUInt(9), 1, 2);
    ratio(w.writeUInt(10), 1, 100);
    ratio(w.writeUInt(11), 1, 10);
    w.writeUInt(18).writeMapHeader(1).writeUInt(0).writeArrayHeader(1).writeInt(-5); // costModels
    w.writeUInt(29).writeUInt(7);
    w.writeUInt(30).writeUInt(5_000_000L); // govActionDeposit
    assertEquals(
        new EnactedParamUpdate(
            OptionalLong.of(300),
            Optional.of(Ratio.of(1, 2)),
            Optional.of(Ratio.of(1, 100)),
            Optional.of(Ratio.of(1, 10)),
            OptionalLong.of(7)),
        EnactedParamUpdate.decode(w.toByteArray()));
  }

  @Test
  void updatesOverlaySigmasOwnParametersInOrderAndTheBlockRollsThemBack() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    s.commitBlock();
    s.beginBlock(point(2));
    byte[] rho = ratio(new CborWriter().writeMapHeader(1).writeUInt(10), 1, 100).toByteArray();
    byte[] nOptAndLifetime =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(8)
            .writeUInt(300)
            .writeUInt(29)
            .writeUInt(7)
            .toByteArray();
    s.applyEnactedParameterUpdates(5, List.of(rho, nOptAndLifetime));
    s.commitBlock();
    assertEquals(
        Map.of(5L, new RewardParams(Ratio.of(1, 100), SIGMAS_OWN.tau(), SIGMAS_OWN.a0(), 300)),
        s.snapshot().stagedRewardParams(),
        "each update overlays the last; the keys none sets keep σ's own values");
    assertEquals(7L, s.govActionLifetime());

    s.rollbackTo(point(1));
    assertEquals(Map.of(), s.snapshot().stagedRewardParams(), "unstaged with the block");
    assertEquals(100L, s.govActionLifetime(), "and the lifetime restored");
  }

  @Test
  void anUpdateWithoutSigmaKeysChangesNothing() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    byte[] depositOnly =
        new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(5_000_000L).toByteArray();
    s.applyEnactedParameterUpdates(5, List.of(depositOnly));
    s.commitBlock();
    assertEquals(Map.of(), s.snapshot().stagedRewardParams());
    assertEquals(100L, s.govActionLifetime());
  }

  @Test
  void anUndecodableUpdateIsSkippedAndTheNextOneStillApplies() {
    LedgerState s = sigma();
    s.beginBlock(point(1));
    byte[] garbage = {(byte) 0xFF};
    byte[] lifetime = new CborWriter().writeMapHeader(1).writeUInt(29).writeUInt(9).toByteArray();
    s.applyEnactedParameterUpdates(5, List.of(garbage, lifetime));
    s.commitBlock();
    assertEquals(9L, s.govActionLifetime());
    assertFalse(s.snapshot().stagedRewardParams().containsKey(5L));
  }
}
