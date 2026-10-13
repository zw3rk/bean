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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X12: the governed Leios parameters follow an enacted update whose quorum threshold, or whose
 * endorser-block execution units, are spelled in any form the ledger decodes.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}). The quorum stake threshold is update key 44, a
 * {@code UnitInterval}, and the endorser-block execution units are key 47, an {@code OrdExUnits}
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:349, :352, :801-812,
 * :843-854}). A {@code UnitInterval} is a {@code BoundedRatio} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295, :544-545}). From decoder version
 * 12, the first of the era that has these keys, it decodes by {@code decodeIntegralRational} then
 * {@code boundRational} ({@code BaseTypes.hs:419-428}): {@code assertTag 30}, a list in either
 * length form ({@code decodeList}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:537-542}) of exactly two
 * {@code Word64} terms, a non-zero denominator, and the value {@code n % d} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272}). Below 12 it
 * is {@code Plain.decodeRationalWithTag}, the same with {@code decodeInteger} terms, a negative one
 * and a bignum included ({@code BaseTypes.hs:396-403}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}); {@code %} reduces and
 * puts the sign on the numerator. {@code ExUnits} from 12 is {@code decodeRecordNamed "ExUnits"
 * (const 2)} over two {@code Word64}s of at most {@code maxBound :: Int64} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-226}): a definite list of two,
 * or an indefinite one closed by its break ({@code Decoder.hs:644-658, :681-699}). The ledger then
 * applies the whole update.
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has no key above 37 ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:468-507}) and reads a bounded ratio
 * with integer terms at every decoder version ({@code BaseTypes.hs:380-393}; {@code
 * Plain.hs:159-168}). The schedule is a reader of updates a verdict already took, so it reads the
 * union: the keys of the pin and the terms of either revision ({@link
 * PParamUpdateGrammar.Rules#STORED}).
 *
 * <p>The path. The RATIFY monitor hands each enacted update to {@link LeiosParamsSchedule#enact}
 * and reports a failure of that call as a warning, so an update the schedule could not read left
 * the committee size, the threshold and the endorser-block limits where they were. Inputs are
 * hand-built CBOR.
 */
final class Regression_x12_leios_schedule_reads_an_enacted_update_as_the_gate_does {

  /** Genesis: committee size 900, τ = 3/4, endorser-block execution units 1 and 1. */
  private static final LeiosGenesisParams FILE =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 1, 1, 4_000_000);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /** {@code {43: 500, 44: tau}}. */
  private static String sizeAndTau(String tau) {
    return "a2 182b 1901f4 182c" + tau;
  }

  /** The parameters in force in epoch 5 after {@code update} is enacted entering it. */
  private static LeiosParams inForceAfter(String update) {
    LeiosParamsSchedule schedule = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    schedule.enact(5, List.of(hex(update)));
    return schedule.paramsFor(5);
  }

  private static void assertSizeAndTau(long size, long num, long den, LeiosParams p) {
    assertEquals(size, p.committeeSize(), "committee size");
    assertEquals(num, p.tauNum(), "τ numerator");
    assertEquals(den, p.tauDen(), "τ denominator");
  }

  /** The transaction gate's verdict on {@code update} under {@code rules}. */
  private static void gate(PParamUpdateGrammar.Rules rules, String update) {
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(hex(update))),
        rules,
        new PParamUpdateGrammar.Sink() {});
  }

  // ---- (-) the spellings the old reader could not read ---------------------------------------

  /** {@code 30([-4, -5])} is {@code 4 % 5}. The old reader took major type 0 terms only. */
  @Test
  void aThresholdOfTwoNegativeTermsIsInForce() {
    assertSizeAndTau(500, 4, 5, inForceAfter(sizeAndTau("d81e 82 23 24")));
  }

  /** {@code 30([2(h'04'), 2(h'05')])} and the negative pair {@code 30([3(h'03'), 3(h'04')])}. */
  @Test
  void aThresholdOfBignumTermsIsInForce() {
    assertSizeAndTau(500, 4, 5, inForceAfter(sizeAndTau("d81e 82 c24104 c24105")));
    assertSizeAndTau(500, 4, 5, inForceAfter(sizeAndTau("d81e 82 c34103 c34104")));
  }

  /**
   * {@code 30([_ 4, 5])}, which the gate admits at the Dijkstra decoder version. The old reader
   * required a definite list of two.
   */
  @Test
  void aThresholdInAnIndefiniteListIsInForce() {
    String update = sizeAndTau("d81e 9f 04 05 ff");
    assertDoesNotThrow(() -> gate(PParamUpdateGrammar.Rules.DIJKSTRA, update));
    assertSizeAndTau(500, 4, 5, inForceAfter(update));
    // The same threshold between two other keys, in an indefinite map.
    assertSizeAndTau(
        500, 4, 5, inForceAfter("bf 182c d81e 9f 04 05 ff 182b 1901f4 1830 1a00064000 ff"));
  }

  /**
   * {@code {43: 500, 47: [_ 10000000, 10000000000], 48: 409600}}: the execution units in the
   * indefinite form of their record, which the gate admits at the Dijkstra decoder version. The old
   * reader required a definite list of two and applied none of the update.
   */
  @Test
  void endorserBlockExUnitsInAnIndefiniteRecordAreInForce() {
    String update = "a3 182b 1901f4 182f 9f 1a00989680 1b00000002540be400 ff 1830 1a00064000";
    assertDoesNotThrow(() -> gate(PParamUpdateGrammar.Rules.DIJKSTRA, update));

    LeiosGenesisParams applied = LeiosParamsSchedule.applyUpdate(FILE, hex(update));
    assertEquals(500, applied.committeeSize());
    assertEquals(10_000_000L, applied.maxEndorserBlockExecutionUnitsMemory());
    assertEquals(10_000_000_000L, applied.maxEndorserBlockExecutionUnitsSteps());
    assertEquals(409_600, applied.maxRefScriptSizePerEndorserBlock());

    LeiosParamsSchedule schedule = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    schedule.enact(5, List.of(hex(update)));
    assertEquals(500, schedule.paramsFor(5).committeeSize());
    assertEquals(409_600, schedule.maxRefScriptSizePerEbFor(5));
    assertEquals(4_000_000, schedule.maxRefScriptSizePerEbFor(4), "not before the boundary");
  }

  // ---- (+) the valid neighbour: what the old reader already read right -----------------------

  /**
   * The canonical spellings: a definite pair of unsigned terms, in lowest terms or not, and a
   * definite execution-units pair; every Leios key beside them, and a key that is not one.
   */
  @Test
  void aCanonicalUpdateIsReadAsBefore() {
    assertSizeAndTau(500, 4, 5, inForceAfter(sizeAndTau("d81e 82 04 05")));
    assertSizeAndTau(500, 4, 5, inForceAfter(sizeAndTau("d81e 82 08 0a")));
    // {2: 7, 40: 2000, 41: 5000, 42: 30000, 43: 500, 44: 30([4, 5]), 45: 200000, 46: 2000000,
    //  47: [10000000, 10000000000], 48: 409600}
    String every =
        "aa 02 07 1828 1907d0 1829 191388 182a 197530 182b 1901f4 182c d81e 82 04 05"
            + " 182d 1a00030d40 182e 1a001e8480 182f 82 1a00989680 1b00000002540be400"
            + " 1830 1a00064000";
    assertDoesNotThrow(() -> gate(PParamUpdateGrammar.Rules.DIJKSTRA, every));
    assertEquals(
        new LeiosGenesisParams(
            2_000,
            5_000,
            30_000,
            500,
            Ratio.of(4, 5),
            200_000,
            2_000_000,
            10_000_000L,
            10_000_000_000L,
            409_600),
        LeiosParamsSchedule.applyUpdate(FILE, hex(every)));
    // An update of no Leios key changes nothing.
    assertEquals(FILE, LeiosParamsSchedule.applyUpdate(FILE, hex("a2 00 182c 09 d81e 82 03 0a")));
  }

  /**
   * What no ledger decodes as these fields stays refused: a threshold above one, with a zero
   * denominator or below zero ({@code BaseTypes.hs:349-361, :366-379, :559-561}; {@code
   * DecCBOR.hs:269}), and execution units of three fields ({@code Decoder.hs:655-657}).
   */
  @Test
  void anUpdateNoLedgerDecodesStaysRefused() {
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put("τ above one", sizeAndTau("d81e 82 05 04"));
    refused.put("a zero denominator", sizeAndTau("d81e 82 04 00"));
    refused.put("τ below zero", sizeAndTau("d81e 82 23 05"));
    refused.put("execution units of three fields", "a1 182f 83 01 02 03");
    for (Map.Entry<String, String> e : refused.entrySet()) {
      assertThrows(
          TxPartGrammar.Refused.class,
          () -> gate(PParamUpdateGrammar.Rules.DIJKSTRA, e.getValue()),
          e.getKey());
      assertThrows(RuntimeException.class, () -> inForceAfter(e.getValue()), e.getKey());
    }
  }

  // ---- (-) what the gate refuses, the schedule now refuses too -------------------------------

  /**
   * The schedule reads the whole update as the gate does, so what the gate refuses under either
   * era's rules is refused here too: a threshold without tag 30 ({@code DecCBOR.hs:265}; {@code
   * Plain.hs:161}), an execution-units term above {@code maxBound :: Int64} ({@code
   * ExUnits.hs:219-224}), a committee size past {@code Word16} ({@code PParams.hs:348}), a key the
   * era does not have and a key written twice ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-298}). None of these can be in
   * an enacted update; the old reader took each.
   */
  @Test
  void whatTheGateRefusesTheScheduleRefuses() {
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put("a threshold without tag 30", sizeAndTau("82 04 05"));
    refused.put("an execution-units term of 2^63", "a1 182f 82 01 1b8000000000000000");
    refused.put("a committee size of 2^16", "a1 182b 1a00010000");
    refused.put("key 49", "a2 182b 1901f4 1831 01");
    refused.put("key 43 twice", "a2 182b 1901f4 182b 190258");
    for (Map.Entry<String, String> e : refused.entrySet()) {
      for (PParamUpdateGrammar.Rules rules :
          List.of(PParamUpdateGrammar.Rules.CONWAY, PParamUpdateGrammar.Rules.DIJKSTRA)) {
        assertThrows(TxPartGrammar.Refused.class, () -> gate(rules, e.getValue()), e.getKey());
      }
      assertThrows(RuntimeException.class, () -> inForceAfter(e.getValue()), e.getKey());
    }
  }
}
