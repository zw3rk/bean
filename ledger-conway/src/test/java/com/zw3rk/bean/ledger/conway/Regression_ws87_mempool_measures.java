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

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS87(c): {@link Mempool#measures(List)} is the computation {@code LocalTxMonitor}'s {@code
 * GetMeasures}/{@code ReplyGetMeasures} (tags 11/12) reports over. {@link
 * network.protocols.localtxmonitor.Regression_ws87_localtxmonitor_getmeasures} already proves the
 * wire codec and server dispatch against a hand-built {@code Snapshot}; this test proves the
 * aggregation ITSELF — the ex-units summation over held redeemers and the reference-script-byte
 * summation via {@link LedgerValidator#referenceScriptsSize} — is correct, not just well-encoded.
 */
final class Regression_ws87_mempool_measures {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] id(int n) {
    return com.zw3rk.bean.crypto.Blake2b.hash256(new byte[] {(byte) n});
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(coin));
  }

  private static WitnessSet.Redeemer spendRedeemer(long exMem, long exSteps) {
    // The redeemer's Data is I 0: HC29 encodes the witness set, which needs a real item.
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, exMem, exSteps);
  }

  private static WitnessSet witnessWith(WitnessSet.Redeemer r) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(r));
  }

  @Test
  void measuresSumsExUnitsAcrossHeldTransactionsAgainstTheBlockCaps() {
    // No reference inputs here — this test isolates the ex-units-summation half of measures().
    ProtocolParams pparams =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            62_000_000,
            20_000_000_000L);
    Mempool mempool = new Mempool(Map.of(), pparams, -1, 1 << 20);

    Mempool.Tx tx1 =
        MempoolTxs.of(
            new Transaction(id(1), List.of(), List.of(out(1000)), 0),
            witnessWith(spendRedeemer(1000, 2000)));
    Mempool.Tx tx2 =
        MempoolTxs.of(
            new Transaction(id(2), List.of(), List.of(out(2000)), 0),
            witnessWith(spendRedeemer(3000, 4000)));

    List<Mempool.MeasureAggregate> measures = mempool.measures(List.of(tx1, tx2));
    assertEquals(4, measures.size());
    Map<String, Mempool.MeasureAggregate> byName = new HashMap<>();
    measures.forEach(m -> byName.put(m.name(), m));

    assertEquals(4000, byName.get("ex_units_memory").size(), "sums both redeemers' exUnitsMem");
    assertEquals(62_000_000, byName.get("ex_units_memory").capacity());
    assertEquals(6000, byName.get("ex_units_steps").size(), "sums both redeemers' exUnitsSteps");
    assertEquals(20_000_000_000L, byName.get("ex_units_steps").capacity());
    assertEquals(1 << 20, byName.get("transaction_bytes").capacity());
  }

  @Test
  void measuresSumsReferenceScriptBytesViaTheValidatorsResolvedUtxo() {
    // One reference input resolving to a UTxO entry with a known refScriptSize (777B); a second
    // held tx with no reference/spending inputs contributes nothing — proving the sum is taken
    // PER transaction (each its own nonDistinctRefScriptsSize), not a single shared accumulator.
    Transaction.Input refInput = new Transaction.Input(filled(32, 0x0B), 0);
    UtxoEntry refEntry =
        new UtxoEntry(500L, null, null, MultiAsset.EMPTY, null, null, null, null, 777);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(refInput, refEntry);

    // No execution-unit caps here — this test isolates the reference-script-byte-summation half.
    ProtocolParams pparams =
        new ProtocolParams(
            0,
            0,
            0,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            0,
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0);
    Mempool mempool = new Mempool(tip, pparams, -1, 1 << 20);

    Transaction withRefInput =
        new Transaction(
            id(1),
            List.of(),
            List.of(out(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(refInput),
            -1,
            -1,
            List.of(),
            List.of());
    Transaction withoutRefInput = new Transaction(id(2), List.of(), List.of(out(2000)), 0);

    Mempool.Tx tx1 = MempoolTxs.of(withRefInput);
    Mempool.Tx tx2 = MempoolTxs.of(withoutRefInput);

    List<Mempool.MeasureAggregate> measures = mempool.measures(List.of(tx1, tx2));
    Map<String, Mempool.MeasureAggregate> byName = new HashMap<>();
    measures.forEach(m -> byName.put(m.name(), m));

    assertEquals(
        777,
        byName.get("reference_scripts_bytes").size(),
        "only the tx with the reference input contributes its resolved refScriptSize");
    // Conway: the served array carries no maxRefScriptSizePerBlock, so the cap is the hardcoded
    // 1 MiB constant (ProtocolParams#refScriptSizeCapPerBlock's MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET
    // fallback), independent of this pparams instance's own (unset) fields.
    assertEquals(
        LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_BLOCK,
        byName.get("reference_scripts_bytes").capacity());
  }
}
