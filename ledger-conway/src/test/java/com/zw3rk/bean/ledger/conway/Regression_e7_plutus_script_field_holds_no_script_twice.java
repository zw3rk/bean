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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * E7: from Conway a Plutus-script witness field (key 3, 6 or 7) holds no script twice.
 *
 * <p><b>The rule</b>, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:744-754}: from decoder version 9 ({@code
 * :733-742}) the reader of keys 3, 6 and 7 is {@code scriptDecoderV9}, {@code
 * decodeMapLikeEnforceNoDuplicates} keyed by the script hash, which fails when the map is smaller
 * than the number of scripts read ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:824-846, :1033-1053}).
 * The key is the script's hash ({@code asHashedScriptPair}, {@code TxWits.hs:766-770}), which
 * covers the language tag and the script bytes, so within one field two scripts are one element
 * exactly when their bytes are equal. Below 9 the reader is {@code scriptDecoder}, {@code
 * Map.fromList}, which keeps one of them ({@code :756-764}). The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code TxWits.hs:700-732}; {@code
 * Decoder.hs:799-821, :1008-1028}).
 *
 * <p>Before the fix bean kept every copy of a script, and the script-hash checks that follow fold
 * the copies into one hash, so a transaction the network refuses at decode was applied. Hand-built
 * inputs.
 */
final class Regression_e7_plutus_script_field_holds_no_script_twice {

  private static final byte[] SCRIPT = {0x4d, 0x01, 0x00, 0x00, 0x33};
  private static final byte[] OTHER_SCRIPT = {0x4d, 0x01, 0x00, 0x00, 0x34};

  private static final int[] PLUTUS_KEYS = {3, 6, 7};

  /** {@code {key: value}}. */
  private static byte[] wits(int key, byte[] value) {
    return cat(hex("a1"), new byte[] {(byte) key}, value);
  }

  private static List<byte[]> segments(byte[] witnessSet) {
    return List.of(cat(hex("81"), MIN_BODY), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
  }

  /** The same script twice, in each spelling of the field's list. */
  private static byte[][] twice() {
    return new byte[][] {
      cat(hex("82"), bstr(SCRIPT), bstr(SCRIPT)),
      cat(hex("d90102"), hex("82"), bstr(SCRIPT), bstr(SCRIPT)),
      cat(hex("9f"), bstr(SCRIPT), bstr(SCRIPT), hex("ff")),
      cat(hex("83"), bstr(SCRIPT), bstr(OTHER_SCRIPT), bstr(SCRIPT)),
    };
  }

  @Test
  void aScriptHeldTwiceIsRefusedFromConway() {
    for (int key : PLUTUS_KEYS) {
      for (byte[] field : twice()) {
        byte[] ws = wits(key, field);
        for (int major : new int[] {9, 10, 11, 12}) {
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeWitnessSet(ws, major),
              "key " + key + " @" + major);
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeTransaction(tx(MIN_BODY, ws, hex("f6")), major),
              "key " + key + " on the wire @" + major);
        }
        assertThrows(
            RuntimeException.class,
            () -> ConwayBlockBody.decode(segments(ws)),
            "key " + key + " (Conway block)");
      }
    }
  }

  /** Below decoder version 9 the field is {@code Map.fromList}: the repeat is not a failure. */
  @Test
  void aScriptHeldTwiceDecodesBeforeConway() {
    for (int key : PLUTUS_KEYS) {
      byte[] ws = wits(key, cat(hex("82"), bstr(SCRIPT), bstr(SCRIPT)));
      assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(ws, 8), "key " + key);
      assertTrue(
          ConwayBlockBody.decode(segments(ws), true).transactions().get(0).decoded(),
          "key " + key + " (pre-Conway block)");
    }
  }

  /** The valid neighbours: two different scripts in one field; one script in two languages. */
  @Test
  void distinctScriptsDecodeAtEveryVersion() {
    for (int key : PLUTUS_KEYS) {
      byte[] ws = wits(key, cat(hex("82"), bstr(SCRIPT), bstr(OTHER_SCRIPT)));
      for (int major : new int[] {8, 9, 11, 12}) {
        WitnessSet decoded = ConwayTx.decodeWitnessSet(ws, major);
        assertEquals(2, scripts(decoded), "key " + key + " @" + major);
      }
      assertTrue(ConwayBlockBody.decode(segments(ws)).transactions().get(0).decoded());
    }
    // The same bytes under V1 and under V2 are two scripts: the language tag is hashed too.
    byte[] twoLanguages =
        cat(hex("a2"), hex("03"), hex("81"), bstr(SCRIPT), hex("06"), hex("81"), bstr(SCRIPT));
    for (int major : new int[] {9, 11, 12}) {
      WitnessSet decoded = ConwayTx.decodeWitnessSet(twoLanguages, major);
      assertEquals(1, decoded.plutusV1Scripts().size());
      assertEquals(1, decoded.plutusV2Scripts().size());
    }
  }

  private static int scripts(WitnessSet decoded) {
    return decoded.plutusV1Scripts().size()
        + decoded.plutusV2Scripts().size()
        + decoded.plutusV3Scripts().size();
  }
}
