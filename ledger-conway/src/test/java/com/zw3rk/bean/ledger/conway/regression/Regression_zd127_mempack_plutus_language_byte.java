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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * ZD127: the {@code Language} byte of a tag-5 MemPack reference script. {@code Language} is a
 * derived {@code Enum}/{@code Bounded} over PlutusV1..PlutusV4 (cardano-ledger {@code 9df9f98c},
 * {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:270-277}), so only the
 * bytes 0..3 name a language; any other byte fails the reference unpack. The decoder used to
 * re-encode every byte as {@code language + 1}.
 */
final class Regression_zd127_mempack_plutus_language_byte {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final String ADA_VALUE = "0200eedd01";

  /** tag 5, NoDatum, Plutus script (script tag 1), the given language byte, a 3-byte body. */
  private static MemorySegment output(String languageByte) {
    return MemorySegment.ofArray(
        HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "01" + languageByte + "03aabbcc"));
  }

  @Test
  void languageBytesZeroToThreeDecodeToScriptTypesOneToFour() {
    for (int language = 0; language <= 3; language++) {
      byte[] cbor = MemPackTxOut.toConwayTxOut(output(String.format("%02x", language)), 0);
      // The script is #6.24(bstr .cbor [type, body]); its inner bytes end [type, h'aabbcc'].
      String script = String.format("82%02x43aabbcc", language + 1);
      assertTrue(
          HEX.formatHex(cbor).endsWith(script),
          "language " + language + " -> type " + (language + 1));
    }
  }

  @Test
  void aLanguageByteOutsideTheEnumIsRefused() {
    for (String bad : new String[] {"04", "05", "7f", "80", "ff"}) {
      IllegalStateException refusal =
          assertThrows(
              IllegalStateException.class,
              () -> MemPackTxOut.toConwayTxOut(output(bad), 0),
              "language byte " + bad);
      assertTrue(refusal.getMessage().contains("Language tag"), refusal.getMessage());
      assertThrows(
          IllegalStateException.class, () -> MemPackTxOut.toUtxoEntry(output(bad), 0), bad);
    }
  }
}
