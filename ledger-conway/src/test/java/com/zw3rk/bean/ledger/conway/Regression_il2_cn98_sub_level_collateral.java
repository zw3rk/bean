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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CN98: Dijkstra SubUtxo never validates or consumes a sub-level's collateral (its collateral
 * failures are Impossible, {@code SubUtxo.hs:320-328}), so the forge re-judge must not drop a packed
 * hierarchy because a SUB-level collateral names an un-packed mempool producer. The top level's
 * collateral is still judged ({@code Utxo.hs}), and is still dropped.
 */
final class Regression_il2_cn98_sub_level_collateral {

  private static final Transaction.Input BASE_A = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input BASE_B = new Transaction.Input(filled(32, 0x02), 0);
  private static final byte[] SUB_ID = filled(32, 0x10);
  private static final byte[] TOP_ID = filled(32, 0x11);
  private static final byte[] OTHER_ID = filled(32, 0x20);
  private static final byte[] OTHER_TOP_ID = filled(32, 0x21);
  private static final Transaction.Input UNPACKED = new Transaction.Input(OTHER_ID, 0);

  private static Transaction.Collateral collateralOn(Transaction.Input in) {
    return new Transaction.Collateral(List.of(in), null, 0);
  }

  /** A hierarchy whose sub / top level carry the given collateral. */
  private static Mempool.Tx hier(Transaction.Collateral sub, Transaction.Collateral top) {
    return hierarchy(
        tx(SUB_ID, List.of(BASE_A), List.of(), sub), tx(TOP_ID, List.of(BASE_B), List.of(), top));
  }

  /** A held hierarchy producing {@code OTHER_ID}, which is NOT packed. */
  private static Mempool.Tx unpackedProducer() {
    return hierarchy(
        tx(OTHER_ID, List.of(new Transaction.Input(filled(32, 0x03), 0)), List.of(), Transaction.Collateral.NONE),
        tx(OTHER_TOP_ID, List.of(new Transaction.Input(filled(32, 0x04), 0)), List.of(), Transaction.Collateral.NONE));
  }

  @Test
  void subLevelCollateralNamingAnUnpackedProducerIsRetained() {
    Mempool.Tx tx = hier(collateralOn(UNPACKED), Transaction.Collateral.NONE);
    Mempool.Tx other = unpackedProducer();
    assertEquals(
        List.of(tx), Mempool.retainForgeable(List.of(tx, other), List.of(tx), null, null)); // CN98
  }

  @Test
  void topLevelCollateralNamingAnUnpackedProducerIsStillDropped() {
    Mempool.Tx tx = hier(Transaction.Collateral.NONE, collateralOn(UNPACKED));
    Mempool.Tx other = unpackedProducer();
    assertEquals(
        List.of(), Mempool.retainForgeable(List.of(tx, other), List.of(tx), null, null)); // -
  }

  @Test
  void aHierarchyWithoutCollateralIsRetained() {
    Mempool.Tx tx = hier(Transaction.Collateral.NONE, Transaction.Collateral.NONE);
    assertEquals(List.of(tx), Mempool.retainForgeable(List.of(tx), List.of(tx), null, null)); // +
  }

  // ── fixtures (as Regression_e30_no_intra_hierarchy_input_skip) ───────────────────────────────

  private static Mempool.Tx hierarchy(Transaction sub, Transaction top) {
    byte[] topRaw = raw(top);
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(topRaw)
            .writeEncoded(wits)
            .writeNull()
            .toByteArray();
    return new Mempool.Tx(
        top,
        new WitnessSet(List.of()),
        topRaw,
        wits,
        null,
        standalone,
        true,
        standalone.length,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        List.of(
            new TxLevelProjection.TxLevel(sub.txId(), raw(sub), sub, List.of(), false),
            new TxLevelProjection.TxLevel(top.txId(), topRaw, top, List.of(), true)));
  }

  private static byte[] raw(Transaction t) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeBytes(t.txId()).toByteArray();
  }

  private static Transaction tx(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Input> refs,
      Transaction.Collateral collateral) {
    return new Transaction(
        txId,
        inputs,
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000L))),
        0L,
        0L,
        0L,
        Certificates.NONE,
        collateral,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        refs,
        -1,
        -1L,
        List.of(),
        List.of());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
