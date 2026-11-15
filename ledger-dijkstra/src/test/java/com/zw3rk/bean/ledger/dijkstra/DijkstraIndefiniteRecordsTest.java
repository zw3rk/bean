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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, Dijkstra: the records only the Dijkstra decoders read, as indefinite-length arrays.
 *
 * <p>cardano-ledger at the Leios pin {@code d93c6546}: {@code decodeRecordSum "Credential"} from
 * decoder version 12 ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:327-343}),
 * {@code decodeRecordNamed "AccountBalanceInterval" (const 2)} ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:668-680}), {@code decodeRecordNamed
 * "DijkstraSubTx" (const 3)} ({@code Dijkstra/Tx.hs:182-189}), {@code decodeRecordSum
 * "DijkstraNativeScriptRaw"} ({@code Dijkstra/Scripts.hs:292-315}) and the redeemer map value, a
 * tuple read by {@code decodeRecordNamed} from decoder version 12 ({@code DecCBOR.hs:296-302}).
 * Mirrors dataset samples {@code dijkstra:credential/valid}, {@code
 * dijkstra:account_balance_interval/valid}, {@code dijkstra:sub_transaction_body/valid}, {@code
 * dijkstra:native_script/valid} (hand-built bytes).
 */
final class DijkstraIndefiniteRecordsTest {

  private static byte[] hex(String... parts) {
    return HexFormat.of().parseHex(String.join("", parts).replace(" ", ""));
  }

  private static String h28(String b) {
    return "581c" + b.repeat(28);
  }

  private static String h32(String b) {
    return "5820" + b.repeat(32);
  }

  // ---- credential ----

  @Test
  void indefiniteCredentialIsDecodedAndExcessTermsAreRefused() {
    for (String c : new String[] {"82 00 " + h28("11"), "9f 00 " + h28("11") + " ff"}) {
      CborReader r = new CborReader(MemorySegment.ofArray(hex(c)));
      assertFalse(DijkstraCredentials.decode(r).isScript(), c);
      assertFalse(r.hasRemaining(), c);
    }
    assertThrows(
        RuntimeException.class,
        () ->
            DijkstraCredentials.decode(
                new CborReader(MemorySegment.ofArray(hex("9f 00 " + h28("11") + " 00 ff")))));
    assertThrows(
        RuntimeException.class,
        () ->
            DijkstraCredentials.decode(
                new CborReader(MemorySegment.ofArray(hex("83 00 " + h28("11") + " 00")))));
  }

  // ---- account_balance_interval ----

  @Test
  void indefiniteAccountBalanceIntervalIsDecoded() {
    String key = "82 00 " + h28("11");
    for (String interval : new String[] {"82 01 f6", "9f 01 f6 ff"}) {
      AccountBalanceIntervals a =
          AccountBalanceIntervals.decode(hex("a1 " + key + interval), LeiosPrototype.NONE);
      assertEquals(1, a.entries().size(), interval);
    }
    AccountBalanceIntervals two =
        AccountBalanceIntervals.decode(
            hex("a2 " + key + "9f 01 f6 ff 82 00 " + h28("22") + "82 f6 05"), LeiosPrototype.NONE);
    assertEquals(2, two.entries().size());
    assertThrows(
        RuntimeException.class,
        () ->
            AccountBalanceIntervals.decode(
                hex("a1 " + key + "9f 01 f6 00 ff"), LeiosPrototype.NONE));
  }

  // ---- witness set, through the transaction decoder ----

  private static final String BODY =
      "a3 00 81 82 " + h32("11") + " 00 01 81 a2 00 581d 60" + "00".repeat(28) + " 01 01 02 01";

  private static DijkstraTx.DecodedTransaction tx(String witnessSet) {
    return DijkstraTx.decodeTransaction(hex("83 " + BODY + " " + witnessSet + " f6"));
  }

  @Test
  void indefiniteGuardScriptAfterAnIndefiniteLeafIsRecognisedAndTyped() {
    // {1: [[_ 0, h] , [_ 6, [1, h]]]}: Conway's native-script decoder refuses tag 6; the Dijkstra
    // scan must read past the first script's break to find the guard arm, not stumble on it.
    String ws = "a1 01 82 9f 00 " + h28("11") + " ff 9f 06 82 01 " + h28("22") + " ff";
    assertEquals(
        DijkstraWitnessSet.Novelty.SCRIPT_REQUIRE_GUARD, DijkstraWitnessSet.recognise(hex(ws)));
    assertTrue(tx(ws).witnessSet().isPresent(), "the guard arm is typed (T14), not refused");
  }

  @Test
  void nestedIndefiniteScriptsAreScannedToTheirBreaks() {
    String ws =
        "a1 01 81 9f 01 9f 9f 00 " + h28("11") + " ff 9f 06 82 01 " + h28("22") + " ff ff ff";
    assertEquals(
        DijkstraWitnessSet.Novelty.SCRIPT_REQUIRE_GUARD, DijkstraWitnessSet.recognise(hex(ws)));
  }

  @Test
  void indefiniteGuardingRedeemerKeyIsRecognised() {
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER,
        DijkstraWitnessSet.recognise(hex("a1 05 a1 9f 06 00 ff 82 00 82 01 02")));
  }

  @Test
  void aWitnessSetWithAnIndefiniteVkeyWitnessKeepsItsScript() {
    String vk = h32("aa");
    String sig = "5840" + "bb".repeat(64);
    var ws = tx("a2 00 81 9f " + vk + sig + " ff 01 81 82 00 " + h28("11")).witnessSet();
    assertEquals(1, ws.orElseThrow().vkeyWitnesses().size());
    assertEquals(1, ws.orElseThrow().nativeScripts().size());
  }

  @Test
  void indefiniteRedeemerMapValueIsAcceptedAtDecoderVersion12() {
    var ws = tx("a1 05 a1 82 00 00 9f 00 82 01 02 ff").witnessSet();
    assertEquals(1, ws.orElseThrow().redeemers().size());
  }

  // ---- sub_transaction ----

  private static final String SUB_BODY =
      "a2 00 81 82 " + h32("33") + " 00 01 81 a2 00 581d 60" + "00".repeat(28) + " 01 01";

  @Test
  void indefiniteSubTransactionIsDecoded() {
    for (String sub : new String[] {"83 " + SUB_BODY + " a0 f6", "9f " + SUB_BODY + " a0 f6 ff"}) {
      var subs = SubTransaction.decodeOrderedSet(hex("81 " + sub), LeiosPrototype.NONE);
      assertEquals(1, subs.size(), sub);
    }
    assertThrows(
        RuntimeException.class,
        () ->
            SubTransaction.decodeOrderedSet(
                hex("81 9f " + SUB_BODY + " a0 f6 00 ff"), LeiosPrototype.NONE));
  }
}
