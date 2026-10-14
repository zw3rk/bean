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

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, witnesses: the {@code vkeywitness}, bootstrap witness, native script and redeemer
 * records as indefinite-length arrays, and the trailing-byte check on the witness set.
 *
 * <p>cardano-ledger: {@code decodeRecordNamed "WitVKey" (const 2)} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/WitVKey.hs:106-110}), {@code decodeRecordNamed
 * "BootstrapWitness" (const 4)} ({@code Keys/Bootstrap.hs:111-116}), {@code Summands "TimelockRaw"}
 * ({@code eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}), the redeemer key as a
 * {@code CBORGroup} ({@code Group.hs:33-35}), {@code decodeRecordNamed "Redeemer"} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:591-599}) — read by the typed readers in
 * either spelling — and the redeemer map value, the pair instance {@code decodeTuple 2}, which
 * refuses the indefinite spelling below decoder version 12 ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295}), all at {@code
 * a8202cd7f3}. {@code ex_units} is RecD below decoder version 12 ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-230}): only the definite and
 * the header-first form are valid there, which the walk enforces. Mirrors the dataset's {@code dijkstra:transaction_witness_set}, {@code
 * dijkstra:redeemers} and {@code conway:native_script} samples (hand-built bytes).
 */
class ConwayIndefiniteWitnessesTest {

  private static final String VK = "5820" + "aa".repeat(32);
  private static final String SIG = "5840" + "bb".repeat(64);
  private static final String SCRIPT = "82 00 " + h28("11"); // [0, key hash]

  private static WitnessSet decode(String ws) {
    return ConwayTx.decodeWitnessSet(hex(ws));
  }

  // ---- the truncation: a stray break ended the set early and the rest was silently lost ----

  @Test
  void aScriptAfterAnIndefiniteVkeyWitnessIsNotLost() {
    WitnessSet w = decode("a2 00 81 9f " + VK + SIG + " ff 01 81 " + SCRIPT);
    assertEquals(1, w.vkeyWitnesses().size());
    assertEquals(1, w.nativeScripts().size());
  }

  @Test
  void witnessSetWithBytesAfterItIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("a1 00 80 00"));
    assertThrows(RuntimeException.class, () -> decode("a1 01 81 " + SCRIPT + " ff"));
  }

  // ---- vkey witnesses ----

  @Test
  void indefiniteVkeyWitnessesAreReadWhereverTheyStand() {
    WitnessSet w = decode("a1 00 82 9f " + VK + SIG + " ff 82 " + VK + SIG);
    assertEquals(2, w.vkeyWitnesses().size());
    assertEquals(1, decode("a1 00 81 9f " + VK + SIG + " ff").vkeyWitnesses().size());
    assertEquals(1, decode("a1 00 81 82 " + VK + SIG).vkeyWitnesses().size());
  }

  @Test
  void vkeyWitnessWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("a1 00 81 9f " + VK + SIG + " 00 ff"));
  }

  // ---- bootstrap witnesses ----

  @Test
  void indefiniteBootstrapWitnessIsValidAndDefiniteTwinStillIs() {
    String fields = VK + SIG + "5820" + "cc".repeat(32) + "40";
    for (String w : new String[] {"9f " + fields + " ff", "84 " + fields}) {
      WitnessSet ws = decode("a1 02 81 " + w);
      assertInstanceOf(WitnessSet.BootstrapWitness.Valid.class, ws.bootstrapWitnesses().get(0));
    }
    // X16: an excess term fails the witness set; the item is not kept as a malformed witness.
    assertThrows(RuntimeException.class, () -> decode("a1 02 81 9f " + fields + " 00 ff"));
  }

  // ---- native scripts ----

  @Test
  void indefiniteNativeScriptsOfEveryShapeAreDecoded() {
    String leaf = "9f 00 " + h28("11") + " ff";
    WitnessSet all = decode("a1 01 81 9f 01 9f " + leaf + " " + SCRIPT + " ff ff");
    assertEquals(
        2,
        assertInstanceOf(NativeScript.All.class, all.nativeScripts().get(0).script())
            .scripts()
            .size());
    WitnessSet mof = decode("a1 01 81 9f 03 02 9f " + leaf + " " + SCRIPT + " ff ff");
    assertInstanceOf(NativeScript.MOf.class, mof.nativeScripts().get(0).script());
    assertInstanceOf(
        NativeScript.InvalidBefore.class,
        decode("a1 01 81 9f 04 05 ff").nativeScripts().get(0).script());
    assertInstanceOf(
        NativeScript.InvalidHereafter.class,
        decode("a1 01 81 82 05 05").nativeScripts().get(0).script());
  }

  @Test
  void aSiblingAfterAnIndefiniteNativeScriptIsKept() {
    WitnessSet w = decode("a1 01 82 9f 00 " + h28("11") + " ff " + SCRIPT);
    assertEquals(2, w.nativeScripts().size());
  }

  @Test
  void indefiniteNativeScriptWithAnExcessTermOrNoBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> decode("a1 01 81 9f 04 05 00 ff"));
    assertThrows(RuntimeException.class, () -> decode("a1 01 82 9f 04 05 " + SCRIPT));
    assertThrows(RuntimeException.class, () -> decode("a1 01 81 9f 01 80 00 ff"));
  }

  // ---- redeemers ----

  private static final String KEY = "82 00 00"; // [spend, 0]
  private static final String EX = "82 01 02"; // [mem, steps]

  /**
   * The typed reader reads both spellings of the key and of {@code ex_units}; the version gate on
   * the map value is the walk's ({@code TxPartGrammar}), tested in {@link
   * ConwayRedeemerValueVersionGateTest}. At the grammar level the key and {@code ex_units} are
   * {@code RecD} records: below decoder version 12 only the definite form and the header-first
   * form are valid, so the indefinite spelling is a Dijkstra (12) one.
   */
  @Test
  void typedReaderReadsIndefiniteRedeemerKeyAndExUnits() {
    for (int pm : new int[] {9, 10, 11, 12}) {
      WitnessSet w = ConwayTx.decodeWitnessSet(hex("a1 05 a1 9f 00 00 ff 82 00 9f 01 02 ff"), pm);
      assertEquals(1, w.redeemers().size(), "protocol " + pm);
    }
  }

  @Test
  void indefiniteRedeemerMapValueIsGatedByTheWalkAtTheDecoderVersion() {
    // inside a definite map, so nothing but the tuple spelling decides (decodeTuple, DecCBOR.hs).
    byte[] ws = hex("a1 05 a1 " + KEY + " 9f 00 " + EX + " ff");
    for (int v : new int[] {9, 11}) {
      assertThrows(
          RuntimeException.class,
          () -> walked(ws, v),
          "decoder version " + v);
    }
    assertEquals(
        1,
        ConwayTx.decodeWitnessSet(walked(ws, 12), 12).redeemers().size());
  }

  private static byte[] walked(byte[] part, int decoderVersion) {
    return TxPartGrammar.readPart(
        new CborReader(MemorySegment.ofArray(part)), TxPartGrammar.Part.WITNESS_SET, decoderVersion);
  }

  @Test
  void definiteRedeemerMapValueIsAcceptedAtEveryVersion() {
    for (int pm : new int[] {9, 11, 12}) {
      assertEquals(
          1,
          ConwayTx.decodeWitnessSet(hex("a1 05 a1 " + KEY + " 82 00 " + EX), pm)
              .redeemers()
              .size());
    }
  }

  @Test
  void redeemerMapValueWithAnExcessTermIsRefusedAtVersion12() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeWitnessSet(hex("a1 05 a1 " + KEY + " 9f 00 " + EX + " 00 ff"), 12));
  }

  @Test
  void indefiniteListFormRedeemersAreReadWhereverTheyStand() {
    WitnessSet w = decode("a1 05 82 9f 00 00 00 " + EX + " ff 84 01 00 00 " + EX);
    assertEquals(2, w.redeemers().size());
  }
}
