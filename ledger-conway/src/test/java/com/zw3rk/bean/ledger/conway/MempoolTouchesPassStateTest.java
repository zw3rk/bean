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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link Mempool#touchesPassState(Mempool.Tx)}: besides certificates, withdrawals, direct deposits
 * and governance, a Dijkstra body with key 26 or 27 (account balance intervals), at any level,
 * depends on the reward-account overlay as of its place in the pass.
 */
class MempoolTouchesPassStateTest {

  private static byte[] id(int v) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) v);
    return b;
  }

  private static Transaction plain(int v) {
    return new Transaction(
        id(v),
        List.of(new Transaction.Input(id(0x80 + v), 0)),
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000_000L))),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1L,
        List.of(),
        List.of());
  }

  /** A raw body whose top-level map has exactly the given keys, each with a unit value. */
  private static byte[] bodyWithKeys(long... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (long k : keys) {
      w.writeUInt(k).writeUInt(0);
    }
    return w.toByteArray();
  }

  private static Mempool.Tx tx(List<TxLevelProjection.TxLevel> levels) {
    Transaction top = levels.get(levels.size() - 1).tx();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bodyWithKeys(0))
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Mempool.Tx(
        top,
        new WitnessSet(List.of()),
        levels.get(levels.size() - 1).rawBody(),
        wits,
        null,
        standalone,
        true,
        standalone.length,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        levels);
  }

  private static TxLevelProjection.TxLevel level(
      Transaction t, byte[] rawBody, boolean feeBearing) {
    return new TxLevelProjection.TxLevel(t.txId(), rawBody, t, List.of(), feeBearing);
  }

  @Test
  void aPlainBodyIsNotPassState() {
    Transaction t = plain(1);
    assertFalse(Mempool.touchesPassState(tx(List.of(level(t, bodyWithKeys(0, 1, 2), true)))));
    assertFalse(Mempool.carriesAccountBalanceIntervals(null));
    assertFalse(Mempool.carriesAccountBalanceIntervals(new byte[] {(byte) 0xff, 0x01}));
  }

  @Test
  void aTopLevelAccountBalanceIntervalIsPassState() {
    Transaction t = plain(1);
    assertTrue(Mempool.touchesPassState(tx(List.of(level(t, bodyWithKeys(0, 1, 2, 26), true)))));
    assertTrue(Mempool.touchesPassState(tx(List.of(level(t, bodyWithKeys(0, 27), true)))));
  }

  @Test
  void aSubLevelAccountBalanceIntervalIsPassState() {
    Transaction sub = plain(11);
    Transaction top = plain(1);
    assertTrue(
        Mempool.touchesPassState(
            tx(
                List.of(
                    level(sub, bodyWithKeys(0, 1, 26), false),
                    level(top, bodyWithKeys(0, 1, 23), true)))));
    assertTrue(
        Mempool.touchesPassState(
            tx(
                List.of(
                    level(sub, bodyWithKeys(0, 1), false),
                    level(top, bodyWithKeys(0, 1, 23, 27), true)))));
    assertFalse(
        Mempool.touchesPassState(
            tx(
                List.of(
                    level(sub, bodyWithKeys(0, 1), false),
                    level(top, bodyWithKeys(0, 1, 23, 25), true)))),
        "keys 23 and 25 alone are not account-state dependent");
  }
}
