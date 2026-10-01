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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * WS75 — {@link TxEnvelope#read} frames each part at the decoder version it is given: a {@code
 * RecD} record (cardano-ledger {@code a8202cd7f3} {@code Decoding/Coders.hs:482}) in the body, the
 * witness set or the auxiliary data is {@code 9f ff f1 … fk} at version 9 and {@code 9f f1 … fk ff}
 * at 12, and the parts come back verbatim.
 */
final class TxEnvelopeRecordFramingTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String INPUTS = "d9010281825820" + "11".repeat(32) + "00";
  private static final String MA = "a1581c" + "00".repeat(28) + "a1416101";

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static String body(String value) {
    return "a3" + "00" + INPUTS + "0181" + "82" + "4401020304" + value + "021a00030d40";
  }

  private static String witnesses(String exUnits) {
    return "a105" + "a1" + "820000" + "82" + "d87980" + exUnits;
  }

  /** {@code [body, witnesses, true, aux]}. */
  private static byte[] tx(String body, String witnesses, String aux) {
    return cat("84", body, witnesses, "f5", aux);
  }

  @Test
  void version9ReadsTheHeaderFirstPartsVerbatim() {
    String body = body("9fff" + "1a000f4240" + MA);
    String wits = witnesses("9fff" + "1903e8" + "1a000f4240");
    String aux = "9fff" + "a10102" + "80";
    TxEnvelope.Parts parts = TxEnvelope.read(tx(body, wits, aux), 9);
    assertArrayEquals(cat(body), parts.body());
    assertArrayEquals(cat(wits), parts.witnessSet());
    assertArrayEquals(cat(aux), parts.auxiliaryData());
    assertThrows(RuntimeException.class, () -> TxEnvelope.read(tx(body, wits, aux), 12));
  }

  @Test
  void version12ReadsTheOrdinaryIndefinitePartsVerbatim() {
    String body = body("9f" + "1a000f4240" + MA + "ff");
    String wits = witnesses("9f" + "1903e8" + "1a000f4240" + "ff");
    String aux = "9f" + "a10102" + "80" + "ff";
    TxEnvelope.Parts parts = TxEnvelope.read(tx(body, wits, aux), 12);
    assertArrayEquals(cat(body), parts.body());
    assertArrayEquals(cat(wits), parts.witnessSet());
    assertArrayEquals(cat(aux), parts.auxiliaryData());
    assertThrows(RuntimeException.class, () -> TxEnvelope.read(tx(body, wits, aux), 9));
  }

  @Test
  void eachPartIsJudgedOnItsOwn() {
    String plainBody = body("82" + "1a000f4240" + MA);
    String plainWits = witnesses("82" + "1903e8" + "1a000f4240");
    // one ordinary-indefinite record, in each part in turn, is refused at version 9
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxEnvelope.read(tx(body("9f1a000f4240" + MA + "ff"), plainWits, "f6"), 9));
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxEnvelope.read(tx(plainBody, witnesses("9f1903e81a000f4240ff"), "f6"), 9));
    assertThrows(
        TxEnvelope.Malformed.class,
        () -> TxEnvelope.read(tx(plainBody, plainWits, "9fa1010280ff"), 9));
    // one header-first record, in each part in turn, is refused at version 12
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxEnvelope.read(tx(body("9fff1a000f4240" + MA), plainWits, "f6"), 12));
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxEnvelope.read(tx(plainBody, witnesses("9fff1903e81a000f4240"), "f6"), 12));
    assertThrows(
        TxEnvelope.Malformed.class,
        () -> TxEnvelope.read(tx(plainBody, plainWits, "9fffa1010280"), 12));
  }
}
