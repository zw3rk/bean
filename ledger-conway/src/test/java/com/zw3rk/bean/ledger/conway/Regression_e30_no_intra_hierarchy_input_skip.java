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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E30: no input is skipped for being produced by an earlier level of the same Dijkstra hierarchy.
 * The ledger resolves every level against the UTxO before the whole hierarchy (cardano-ledger
 * {@code a8202cd7f3}: {@code Dijkstra/Rules/Utxo.hs:388-389}, {@code SubUtxo.hs:247}), so such an
 * input is missing. Two sites skipped it: {@code Mempool.externalReadInputs} and {@code
 * ForgeRetention.missingMempoolProducer}.
 */
final class Regression_e30_no_intra_hierarchy_input_skip {

  private static final Transaction.Input BASE_A = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input BASE_B = new Transaction.Input(filled(32, 0x02), 0);
  private static final byte[] SUB_ID = filled(32, 0x10);
  private static final byte[] TOP_ID = filled(32, 0x11);
  private static final Transaction.Input SUB_OUT = new Transaction.Input(SUB_ID, 0);

  private static Mempool.Tx chained() {
    return hierarchy(
        tx(SUB_ID, List.of(BASE_A), List.of()), tx(TOP_ID, List.of(BASE_B), List.of(SUB_OUT)));
  }

  private static Mempool.Tx unchained() {
    return hierarchy(
        tx(SUB_ID, List.of(BASE_A), List.of()), tx(TOP_ID, List.of(BASE_B), List.of()));
  }

  private static List<Transaction.Input> list(Iterable<Transaction.Input> it) {
    List<Transaction.Input> out = new ArrayList<>();
    it.forEach(out::add);
    return out;
  }

  @Test
  void externalReadInputsKeepsAnInputProducedByAnEarlierLevel() {
    assertEquals(List.of(BASE_A, BASE_B, SUB_OUT), list(Mempool.externalReadInputs(chained())));
  }

  @Test
  void externalReadInputsStillListsEveryUtxoInputOnce() {
    assertEquals(List.of(BASE_A, BASE_B), list(Mempool.externalReadInputs(unchained())));
  }

  @Test
  void retainForgeableDropsAHierarchyThatSpendsAnEarlierLevelsOutput() {
    Mempool.Tx tx = chained();
    // No parent state: only the mempool-producer check can judge it. The sub-level's id is a
    // mempool id that is not yet kept when its own hierarchy is judged.
    assertEquals(List.of(), Mempool.retainForgeable(List.of(tx), List.of(tx), null, null));
  }

  @Test
  void retainForgeableKeepsAHierarchyWhoseInputsAllComeFromTheUtxo() {
    Mempool.Tx tx = unchained();
    assertEquals(List.of(tx), Mempool.retainForgeable(List.of(tx), List.of(tx), null, null));
  }

  @Test
  void admissionRefusesTheChainedHierarchyAndAdmitsTheUnchainedOne() {
    assertFalse(newMempool().add(chained()), "the sub-level output is not in the UTxO");
    assertTrue(newMempool().add(unchained()), "positive control");
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────

  private static Mempool newMempool() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(BASE_A, UtxoEntry.ofCoin(5_000));
    base.put(BASE_B, UtxoEntry.ofCoin(5_000));
    return new Mempool(base, new ProtocolParams(0, 0), -1, 1 << 20);
  }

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
      byte[] txId, List<Transaction.Input> inputs, List<Transaction.Input> refs) {
    return new Transaction(
        txId,
        inputs,
        List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(5_000L))),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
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
