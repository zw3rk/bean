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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.Builtins;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * L-DISJ-ENABLE: a repeated redeemer pointer collapses, and the survivor's ex-units are the ones
 * the budget sums.
 *
 * <p>Upstream stores redeemers as {@code Map (PlutusPurpose AsIx) (Data, ExUnits)} and builds that
 * map with {@code Map.fromList}, which keeps the <em>last</em> pair (cardano-ledger {@code
 * a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:552-583}). The legacy
 * list decoder is {@code RedeemersRaw . Map.fromList <$> decodeList}. The map decoder (protocol
 * version 9 and above) conses entries and then {@code NE.reverse}s them before the same {@code
 * fromList}, so wire order is restored and the last on-wire pair still wins. Protocol version 12
 * rejects the list encoding; both encodings that upstream accepts are last-wins. {@code ExUnits}
 * is the map value, so {@code totExUnits} / {@code ExUnitsTooBigUTxO} see only the survivor.
 * Summing every wire copy, or keeping the first, disagrees with the chain.
 */
final class Regression_l_disj_enable_duplicate_exunits {

  /** Between the two copies, so only the 400-mem survivor clears and the 900-mem one does not. */
  private static final long MAX_MEM = 500;

  private static final long FIRST_STEPS = 3;
  private static final long LAST_STEPS = 4;

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 7), 0);

  /**
   * (+) last copy's mem is within {@code maxTxExUnits}; (−) last copy's mem is over it. The other
   * copy is on the opposite side of the cap, so a first-wins or a sum-both budget fails the (+).
   */
  @ParameterizedTest
  @CsvSource({
    "true,900,400,true",
    "true,400,900,false",
    "false,900,400,true",
    "false,400,900,false"
  })
  void survivorExUnitsAreWhatTheBudgetSums(
      boolean mapEncoding, long firstMem, long lastMem, boolean withinBudget) {
    byte[] scriptBytes = filled(4, 0x21);
    WitnessSet witnesses =
        ConwayTx.decodeWitnessSet(witnessBytes(mapEncoding, scriptBytes, firstMem, lastMem));

    assertEquals(1, witnesses.redeemers().size(), "Map.fromList keeps one pointer");
    WitnessSet.Redeemer survivor = witnesses.redeemers().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.SPEND, survivor.tag());
    assertEquals(0, survivor.index());
    assertEquals(lastMem, survivor.exUnitsMem(), "the last copy's mem survives");
    assertEquals(LAST_STEPS, survivor.exUnitsSteps(), "the last copy's steps survive with it");
    assertEquals(
        BigInteger.valueOf(2),
        new CborReader(MemorySegment.ofArray(survivor.redeemerCbor())).readBigInteger(),
        "Data and ExUnits come from the same surviving pair");

    WitnessSet.PlutusScript script = witnesses.plutusV3Scripts().getFirst();
    Transaction tx = spending();
    Map<Transaction.Input, UtxoEntry> utxo = datumless(script);
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () -> ScriptPurposePlan.enforce(tx, witnesses, utxo, true),
            "a collapsed pointer is not an extraneous redeemer, and a V3 spend needs no datum");
    assertEquals(1, plan.purposes().size());
    assertNull(plan.purposes().getFirst().spendingDatum());
    assertEquals(lastMem, plan.purposes().getFirst().redeemer().exUnitsMem());
    assertEquals(LAST_STEPS, plan.purposes().getFirst().redeemer().exUnitsSteps());

    ProtocolParams pparams =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, MAX_MEM, 0);
    LedgerValidator validator = new LedgerValidator(utxo, pparams);
    if (withinBudget) {
      assertDoesNotThrow(
          () -> validator.requireExUnits(tx, witnesses),
          "only the survivor's "
              + lastMem
              + " mem counts; summing both copies or keeping the first would exceed "
              + MAX_MEM);
    } else {
      ValidationException rejected =
          assertThrows(
              ValidationException.class, () -> validator.requireExUnits(tx, witnesses));
      assertTrue(rejected.getMessage().contains("ExUnitsTooBigUTxO"), rejected.getMessage());
      assertTrue(
          rejected.getMessage().contains(lastMem + " mem"),
          "the over-budget total is the survivor, not the sum: " + rejected.getMessage());
    }
  }

  private static byte[] witnessBytes(
      boolean mapEncoding, byte[] scriptBytes, long firstMem, long lastMem) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(5);
    if (mapEncoding) {
      w.writeMapHeader(2);
      mapEntry(w, 1, firstMem, FIRST_STEPS);
      mapEntry(w, 2, lastMem, LAST_STEPS);
    } else {
      w.writeArrayHeader(2);
      listEntry(w, 1, firstMem, FIRST_STEPS);
      listEntry(w, 2, lastMem, LAST_STEPS);
    }
    return w.writeUInt(7).writeArrayHeader(1).writeBytes(scriptBytes).toByteArray();
  }

  /** Conway map value {@code [tag, index] => [data, ex_units]}. */
  private static void mapEntry(CborWriter w, long payload, long mem, long steps) {
    w.writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeEncoded(Builtins.encodeCborInteger(BigInteger.valueOf(payload)))
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(steps);
  }

  /** Legacy list element {@code [tag, index, data, ex_units]}. */
  private static void listEntry(CborWriter w, long payload, long mem, long steps) {
    w.writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeEncoded(Builtins.encodeCborInteger(BigInteger.valueOf(payload)))
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(steps);
  }

  private static Transaction spending() {
    return new Transaction(
        filled(32, 99),
        List.of(SPENT),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Map<Transaction.Input, UtxoEntry> datumless(WitnessSet.PlutusScript script) {
    return Map.of(
        SPENT,
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            0));
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
