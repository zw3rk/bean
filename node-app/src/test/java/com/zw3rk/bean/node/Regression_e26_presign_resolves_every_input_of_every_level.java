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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E26: the pre-sign re-check resolves the spend, reference and collateral inputs of every level
 * against the UTxO <b>before the whole hierarchy</b> (cardano-ledger {@code a8202cd7f3}: {@code
 * Dijkstra/Rules/Utxo.hs:388-389} {@code allInputs ⊆ dom utxo0}; {@code SubUtxo.hs:247} inputs ∪
 * refInputs ⊆ {@code dom originalUtxo}). A later level never resolves against an earlier level's
 * output, so such a hierarchy is dropped.
 */
final class Regression_e26_presign_resolves_every_input_of_every_level {

  private static final long SLOT = 1_000L;
  private static final Transaction.Input BASE_A = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input BASE_B = new Transaction.Input(filled(32, 0x02), 0);
  private static final Transaction.Input BASE_REF = new Transaction.Input(filled(32, 0x03), 0);
  private static final Transaction.Input BASE_COLL = new Transaction.Input(filled(32, 0x04), 0);
  private static final Transaction.Input GONE = new Transaction.Input(filled(32, 0x05), 0);
  private static final byte[] SUB_ID = filled(32, 0x10);
  private static final byte[] TOP_ID = filled(32, 0x11);

  private static Mempool.ForgeValidationState state() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : List.of(BASE_A, BASE_B, BASE_REF, BASE_COLL)) {
      base.put(in, UtxoEntry.ofCoin(5_000));
    }
    return new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20).forgeValidationState(SLOT);
  }

  private static List<Mempool.Tx> retain(Mempool.Tx tx) {
    return Mempool.retainForgeable(List.of(tx), List.of(tx), null, state());
  }

  @Test
  void aHierarchyWhoseInputsAllResolveBeforeItIsKept() {
    Mempool.Tx tx =
        hierarchy(
            tx(SUB_ID, List.of(BASE_A), List.of(BASE_REF), null),
            tx(TOP_ID, List.of(BASE_B), List.of(BASE_REF), BASE_COLL));
    assertEquals(List.of(tx), retain(tx));
  }

  @Test
  void aLaterLevelReferencingAnEarlierLevelsOutputIsDropped() {
    Mempool.Tx tx =
        hierarchy(
            tx(SUB_ID, List.of(BASE_A), List.of(), null),
            tx(TOP_ID, List.of(BASE_B), List.of(new Transaction.Input(SUB_ID, 0)), null));
    assertEquals(List.of(), retain(tx), "the sub-level's output is not in the UTxO before it");
  }

  @Test
  void aLaterLevelSpendingAnEarlierLevelsOutputIsDropped() {
    Mempool.Tx tx =
        hierarchy(
            tx(SUB_ID, List.of(BASE_A), List.of(), null),
            tx(TOP_ID, List.of(new Transaction.Input(SUB_ID, 0)), List.of(), null));
    assertEquals(List.of(), retain(tx));
  }

  @Test
  void aMissingSpendReferenceOrCollateralInputIsDroppedOnEitherLevel() {
    assertEquals(List.of(), retain(single(tx(TOP_ID, List.of(GONE), List.of(), null))), "spend");
    assertEquals(
        List.of(), retain(single(tx(TOP_ID, List.of(BASE_A), List.of(GONE), null))), "reference");
    assertEquals(
        List.of(), retain(single(tx(TOP_ID, List.of(BASE_A), List.of(), GONE))), "collateral");
    assertEquals(
        List.of(),
        retain(
            hierarchy(
                tx(SUB_ID, List.of(BASE_A), List.of(GONE), null),
                tx(TOP_ID, List.of(BASE_B), List.of(), null))),
        "sub-level reference");
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────

  private static Mempool.Tx single(Transaction t) {
    return build(t, List.of(new TxLevelProjection.TxLevel(t.txId(), raw(t), t, List.of(), true)));
  }

  private static Mempool.Tx hierarchy(Transaction sub, Transaction top) {
    return build(
        top,
        List.of(
            new TxLevelProjection.TxLevel(sub.txId(), raw(sub), sub, List.of(), false),
            new TxLevelProjection.TxLevel(top.txId(), raw(top), top, List.of(), true)));
  }

  private static Mempool.Tx build(Transaction top, List<TxLevelProjection.TxLevel> levels) {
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
        levels);
  }

  private static byte[] raw(Transaction t) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeBytes(t.txId()).toByteArray();
  }

  private static Transaction tx(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Input> refs,
      Transaction.Input collateral) {
    return new Transaction(
        txId,
        inputs,
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000L))),
        0L,
        0L,
        0L,
        Certificates.NONE,
        collateral == null
            ? Transaction.Collateral.NONE
            : new Transaction.Collateral(List.of(collateral), null, 0L),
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
