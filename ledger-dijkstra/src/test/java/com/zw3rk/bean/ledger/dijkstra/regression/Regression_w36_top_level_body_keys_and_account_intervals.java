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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.dijkstra.AccountBalanceIntervals;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * The {@code prototype-2026w36} transaction-body delta, and what it must still refuse under {@code
 * prototype-2026w35}. Neither change is visible in the wire's framing, so both are decided by the
 * generation the network's genesis declared — except the {@code account_balance_intervals} key and
 * interval grammars, which ARE self-describing and are therefore checked against the generation as
 * well as read from the bytes: a mismatch is a refusal, never a reinterpretation.
 *
 * <p>All shapes quoted from cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:433-461} — key 24 has no
 *       level guard (both levels), key 27 is guarded {@code | STopTx <- sTxLevel} (top level only).
 *   <li>{@code eras/dijkstra/impl/cddl/data/dijkstra.cddl:137-140,840-846} — {@code
 *       account_balance_intervals = {+ reward_account => account_balance_interval}} (was {@code
 *       credential}), and {@code account_balance_interval} gains a bare {@code coin} arm.
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:654-680} — the fourth
 *       constructor {@code AccountBalanceExact} and its {@code TypeUInt} decode arm.
 * </ul>
 *
 * <p>Under w35 both keys wedge the follow if they arrive: key 24 is rejected as sub-transaction
 * only, and key 27 falls through to Conway's strict unknown-key rejection.
 */
final class Regression_w36_top_level_body_keys_and_account_intervals {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The three mandatory top-level keys, written into an already-open map. */
  private static void writeMandatory(CborWriter w) {
    w.writeUInt(0).writeArrayHeader(0); // inputs
    w.writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000);
    w.writeUInt(2).writeUInt(170_000); // fee
  }

  /**
   * A top-level {@code transaction_body} with the mandatory keys plus whatever {@code extra} adds.
   */
  private static byte[] topLevelBody(int extraKeys, Consumer<CborWriter> extra) {
    CborWriter w = new CborWriter().writeMapHeader(3 + extraKeys);
    writeMandatory(w);
    extra.accept(w);
    return w.toByteArray();
  }

  /** {@code required_top_level_guards = {+ credential => plutus_data/nil}} (key 24). */
  private static void writeRequiredTopLevelGuards(CborWriter w) {
    w.writeUInt(24)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0x24))
        .writeNull();
  }

  /** A w36 {@code account_balance_intervals} value: reward_account => [lower, nil]. */
  private static void writeRewardAccountIntervals(CborWriter w, int key) {
    w.writeUInt(key)
        .writeMapHeader(1)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(2)
        .writeUInt(1_000_000)
        .writeNull();
  }

  // ------------------------------------------------- key 24 at the top level (W4) ----

  @Test
  void w36AdmitsRequiredTopLevelGuardsAtTheTopLevel() {
    DijkstraTransaction body =
        DijkstraTx.decodeBody(
            topLevelBody(
                1,
                Regression_w36_top_level_body_keys_and_account_intervals
                    ::writeRequiredTopLevelGuards),
            LeiosPrototype.W42);
    assertTrue(
        body.requiredTopLevelGuards().isPresent(),
        "TxBody.hs:433 has no STopTx guard on key 24 — it is legal at both levels in w36");
  }

  @Test
  void w35StillRefusesRequiredTopLevelGuardsAtTheTopLevel() {
    byte[] raw =
        topLevelBody(
            1,
            Regression_w36_top_level_body_keys_and_account_intervals::writeRequiredTopLevelGuards);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> DijkstraTx.decodeBody(raw, LeiosPrototype.NONE));
    assertTrue(e.getMessage().contains("24"), e.getMessage());
  }

  // -------------------------------------------- key 27, starting intervals (W4) ----

  @Test
  void w36AdmitsStartingAccountBalanceIntervals() {
    DijkstraTransaction body =
        DijkstraTx.decodeBody(
            topLevelBody(1, w -> writeRewardAccountIntervals(w, 27)), LeiosPrototype.W42);
    assertTrue(body.startingAccountBalanceIntervals().isPresent());
    assertEquals(1, body.startingAccountBalanceIntervalsDecoded().orElseThrow().entries().size());
  }

  @Test
  void w35RefusesStartingAccountBalanceIntervalsByName() {
    byte[] raw = topLevelBody(1, w -> writeRewardAccountIntervals(w, 27));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> DijkstraTx.decodeBody(raw, LeiosPrototype.NONE));
    assertTrue(e.getMessage().contains("27"), e.getMessage());
  }

  // ------------------------------------- account_balance_intervals grammar (W6) ----

  @Test
  void w36KeysIntervalsByRewardAccount() {
    DijkstraTransaction body =
        DijkstraTx.decodeBody(
            topLevelBody(1, w -> writeRewardAccountIntervals(w, 26)), LeiosPrototype.W42);
    AccountBalanceIntervals intervals = body.accountBalanceIntervalsDecoded().orElseThrow();
    assertEquals(1, intervals.entries().size());
    assertTrue(
        intervals.entries().get(0).account() instanceof AccountBalanceIntervals.RewardAccountKey,
        "w36 keys the map by reward_account, not credential");
  }

  @Test
  void w36RefusesACredentialKeyedIntervalMap() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x11))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray();
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> AccountBalanceIntervals.decode(value, LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("reward_account"), e.getMessage());
  }

  @Test
  void w35StillKeysIntervalsByCredentialAndRefusesARewardAccount() {
    byte[] credentialKeyed =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x11))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray();
    AccountBalanceIntervals decoded =
        AccountBalanceIntervals.decode(credentialKeyed, LeiosPrototype.NONE);
    assertTrue(decoded.entries().get(0).account() instanceof AccountBalanceIntervals.CredentialKey);

    byte[] rewardKeyed =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray();
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> AccountBalanceIntervals.decode(rewardKeyed, LeiosPrototype.NONE));
    assertTrue(e.getMessage().contains("credential"), e.getMessage());
  }

  @Test
  void w36AdmitsTheBareCoinExactIntervalArm() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(filled(29, 0xE0))
            .writeUInt(4_200_000)
            .toByteArray();
    AccountBalanceIntervals decoded = AccountBalanceIntervals.decode(value, LeiosPrototype.W42);
    AccountBalanceIntervals.Interval interval = decoded.entries().get(0).interval();
    assertEquals(4_200_000, interval.exactBalance().orElseThrow());
    assertTrue(interval.contains(4_200_000));
    assertTrue(!interval.contains(4_200_001));
  }

  @Test
  void w35RefusesTheBareCoinIntervalArm() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x11))
            .writeUInt(4_200_000)
            .toByteArray();
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> AccountBalanceIntervals.decode(value, LeiosPrototype.NONE));
    assertTrue(e.getMessage().contains("account_balance_interval"), e.getMessage());
  }

  @Test
  void w36RefusesADuplicateRewardAccountKey() {
    byte[] value =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(filled(29, 0xE0))
            .writeUInt(1)
            .writeBytes(filled(29, 0xE0))
            .writeUInt(2)
            .toByteArray();
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> AccountBalanceIntervals.decode(value, LeiosPrototype.W42));
    assertTrue(e.getMessage().contains("duplicate"), e.getMessage());
  }
}
