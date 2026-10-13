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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * {@link TxPartGrammar#checkNativeScript}: one native script, whole, as the ledger decoder reads
 * it. The record-sum is {@code Summands "TimelockRaw"} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}), with the guard arm 6 from
 * decoder version 12 ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:291-316}); a
 * definite header must equal the record size ({@code decodeRecordSum}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-664, :690-698}).
 * Hand-built inputs.
 */
final class TxPartGrammarNativeScriptCheckTest {

  private static final String H28 = "581c" + "1c".repeat(28);

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  private static void refused(String script, int version) {
    assertThrows(
        CborException.class,
        () -> TxPartGrammar.checkNativeScript(hex(script), version),
        script + " @" + version);
  }

  private static void accepted(String script, int version) {
    assertDoesNotThrow(
        () -> TxPartGrammar.checkNativeScript(hex(script), version), script + " @" + version);
  }

  @Test
  void aWellFormedScriptIsAcceptedAtBothVersions() {
    for (int version : new int[] {9, 12}) {
      accepted("82 00 " + H28, version);
      accepted("82 01 82 82 00 " + H28 + " 83 03 01 81 82 04 05", version);
      accepted("9f 00 " + H28 + " ff", version);
    }
  }

  @Test
  void theGuardArmExistsFromDecoderVersion12() {
    accepted("82 06 82 00 " + H28, 12);
    accepted("82 01 81 82 06 82 01 " + H28, 12);
    refused("82 06 82 00 " + H28, 9);
    refused("83 06 82 00 " + H28 + " 00", 12); // [6, credential, extra]
    refused("82 06 82 02 " + H28, 12); // credential tag 2 does not exist
  }

  @Test
  void aWrongFieldCountAnUnknownTagAndAShortKeyHashAreRefused() {
    for (int version : new int[] {9, 12}) {
      refused("83 00 " + H28 + " 00", version);
      refused("82 07 00", version);
      refused("82 00 581b " + "1c".repeat(27), version);
      refused("82 01 d9 0102 80", version); // a tag before the sub-script list
    }
  }

  @Test
  void bytesAfterTheScriptAreRefused() {
    refused("82 00 " + H28 + " 00", 9);
    refused("82 00 " + H28 + " 82 00 " + H28, 12);
  }
}
