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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Task #20 — pre-Conway <b>move-instantaneous-rewards</b> (MIR, certificate tag 6): decode both
 * wire forms ({@code {stake_credential => delta_coin}} distribution and the {@code coin} cross-pot
 * transfer) and apply them to {@link LedgerState}'s pots + reward balances. Synthetic ground truth
 * — every pot/reward delta is hand-computable, no oracle. Positive + negative (unseeded pots, empty
 * distribution). The reward FORMULA is untouched; MIR only shifts money into the pots/balances the
 * boundary calc reads.
 */
final class MoveInstantaneousRewardsTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** Build the raw {@code certificates} array CBOR for a single MIR reward-distribution cert. */
  private static byte[] mirDistributionCerts(int pot, Map<Credential, Long> deltas) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // one certificate
    w.writeArrayHeader(2); // [tag, move_instantaneous_reward]
    w.writeUInt(6); // tag 6 = MIR
    w.writeArrayHeader(2); // [pot, distribution]
    w.writeUInt(pot); // 0 = reserves, 1 = treasury
    w.writeMapHeader(deltas.size());
    for (Map.Entry<Credential, Long> e : deltas.entrySet()) {
      w.writeArrayHeader(2); // stake_credential = [type, hash]
      w.writeUInt(e.getKey().isScript() ? 1 : 0);
      w.writeBytes(e.getKey().hash());
      w.writeInt(e.getValue()); // delta_coin (signed)
    }
    return w.toByteArray();
  }

  /** Build the raw {@code certificates} array CBOR for a single MIR cross-pot transfer cert. */
  private static byte[] mirCrossPotCerts(int pot, long coin) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1);
    w.writeArrayHeader(2);
    w.writeUInt(6);
    w.writeArrayHeader(2);
    w.writeUInt(pot);
    w.writeUInt(coin); // a bare coin ⇒ move to the other pot
    return w.toByteArray();
  }

  private static TxStakeCerts decode(byte[] certs) {
    return StakeDelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(certs)));
  }

  @Test
  void decodesReservesToRewardsDistribution() {
    TxStakeCerts certs =
        decode(mirDistributionCerts(0, Map.of(key(0xAA), 1_000L, key(0xBB), 2_000L)));
    assertEquals(1, certs.mirMoves().size(), "one MIR move decoded");
    MirMove mir = certs.mirMoves().get(0);
    assertTrue(mir.fromReserves(), "pot 0 = reserves");
    assertFalse(mir.isCrossPot(), "a map distribution is not a cross-pot transfer");
    assertEquals(1_000L, mir.rewardDeltas().get(key(0xAA)));
    assertEquals(2_000L, mir.rewardDeltas().get(key(0xBB)));
    assertFalse(certs.isEmpty(), "a MIR-only cert set is not empty");
  }

  @Test
  void decodesTreasuryToRewardsWithSignedDelta() {
    // Allegra+ MIR carries a signed delta_coin — a clawback debits a reward account.
    TxStakeCerts certs = decode(mirDistributionCerts(1, Map.of(key(0xCC), -500L)));
    MirMove mir = certs.mirMoves().get(0);
    assertFalse(mir.fromReserves(), "pot 1 = treasury");
    assertEquals(-500L, mir.rewardDeltas().get(key(0xCC)), "negative delta_coin decoded");
  }

  @Test
  void decodesCrossPotTransfer() {
    TxStakeCerts certs = decode(mirCrossPotCerts(0, 1_000_000L));
    MirMove mir = certs.mirMoves().get(0);
    assertTrue(mir.isCrossPot(), "a bare coin ⇒ cross-pot");
    assertTrue(mir.fromReserves(), "drawn from reserves");
    assertEquals(1_000_000L, mir.crossPotCoin().getAsLong(), "moved to the treasury");
    assertTrue(mir.rewardDeltas().isEmpty(), "no per-credential deltas for a cross-pot move");
  }

  @Test
  void appliesReservesToRewardsDrawingFromReserves() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000L, 1_000_000L, 0L)); // treasury, reserves, fees
    ls.applyMir(MirMove.toRewards(true, Map.of(key(0xAA), 1_000L, key(0xBB), 2_000L)));

    Pots pots = ls.pots().orElseThrow();
    assertEquals(1_000L, pots.treasury(), "treasury untouched (drawn from reserves)");
    assertEquals(997_000L, pots.reserves(), "reserves less the 3,000 distributed");
    assertEquals(1_000L, ls.rewardBalanceOf(key(0xAA)), "credA credited 1,000");
    assertEquals(2_000L, ls.rewardBalanceOf(key(0xBB)), "credB credited 2,000");
  }

  @Test
  void appliesTreasuryToRewardsAndCrossPot() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(50_000L, 1_000_000L, 0L));
    // Treasury → a reward account.
    ls.applyMir(MirMove.toRewards(false, Map.of(key(0xCC), 5_000L)));
    assertEquals(45_000L, ls.pots().orElseThrow().treasury(), "treasury less the 5,000 paid out");
    assertEquals(5_000L, ls.rewardBalanceOf(key(0xCC)));
    // Cross-pot: reserves → treasury.
    ls.applyMir(MirMove.crossPot(true, 10_000L));
    Pots pots = ls.pots().orElseThrow();
    assertEquals(55_000L, pots.treasury(), "treasury gains the cross-pot 10,000");
    assertEquals(990_000L, pots.reserves(), "reserves lose the cross-pot 10,000");
  }

  @Test
  void appliesViaApplyStakeCertsFold() {
    // The projection fold reaches MIR through applyStakeCerts — verify the wiring end to end.
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(0L, 500_000L, 0L));
    TxStakeCerts certs =
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            Map.of(),
            List.of(MirMove.toRewards(true, Map.of(key(0xAA), 7_000L))));
    ls.applyStakeCerts(certs);
    assertEquals(493_000L, ls.pots().orElseThrow().reserves());
    assertEquals(7_000L, ls.rewardBalanceOf(key(0xAA)));
  }

  @Test
  void isANoOpWhenPotsAreUnseeded() {
    // A MIR is a pot move; with no source pot it cannot conserve, so nothing is credited.
    LedgerState ls = new LedgerState();
    ls.applyMir(MirMove.toRewards(true, Map.of(key(0xAA), 1_000L)));
    assertTrue(ls.pots().isEmpty(), "pots stay unseeded");
    assertEquals(0L, ls.rewardBalanceOf(key(0xAA)), "no reward credited without a source pot");
  }

  @Test
  void emptyDistributionLeavesPotsUnchanged() {
    LedgerState ls = new LedgerState();
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    ls.applyMir(MirMove.toRewards(true, Map.of())); // e.g. the {6,[0,{}]} form
    Pots pots = ls.pots().orElseThrow();
    assertEquals(2_000L, pots.reserves(), "no distribution ⇒ reserves unchanged");
    assertEquals(1_000L, pots.treasury(), "treasury unchanged");
  }
}
