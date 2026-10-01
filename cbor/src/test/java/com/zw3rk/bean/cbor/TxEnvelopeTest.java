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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The shared standalone-transaction envelope grammar (WS71, reports/ENV-SECURITY.md C1) and its
 * canonical encoders. Upstream: cardano-ledger {@code a8202cd7f3} {@code Alonzo/Tx.hs:537-553}
 * (decode), {@code :489-513} (Conway encode), {@code Dijkstra/Tx.hs:391-398} (Dijkstra encode).
 */
final class TxEnvelopeTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String B = "a10000"; // {0: 0} — any data item; the reader does not type it
  private static final String W = "a0";

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static TxEnvelope.Defect defect(byte[] tx) {
    return assertThrows(TxEnvelope.Malformed.class, () -> TxEnvelope.read(tx)).defect();
  }

  @Test
  void readsTheFourAcceptedShapesToTheSameParts() {
    byte[][] shapes = {
      cat("84", B, W, "f5", "f6"),
      cat("83", B, W, "f6"),
      cat("9f", B, W, "f5", "f6", "ff"),
      cat("9f", B, W, "f6", "ff"),
    };
    long[] declared = {4, 3, -1, -1};
    boolean[] flag = {true, false, true, false};
    for (int i = 0; i < shapes.length; i++) {
      TxEnvelope.Parts p = TxEnvelope.read(shapes[i]);
      assertArrayEquals(HEX.parseHex(B), p.body());
      assertArrayEquals(HEX.parseHex(W), p.witnessSet());
      assertNull(p.auxiliaryData());
      assertTrue(p.valid());
      assertEquals(flag[i], p.flagPresent());
      assertEquals(declared[i], p.declared());
    }
  }

  @Test
  void readsTheFlagByTokenAndKeepsFalse() {
    TxEnvelope.Parts p = TxEnvelope.read(cat("9f", B, W, "f4", "f6", "ff"));
    assertTrue(p.flagPresent());
    assertFalse(p.valid());
  }

  @Test
  void keepsTheAuxiliaryDataVerbatim() {
    TxEnvelope.Parts p = TxEnvelope.read(cat("9f", B, W, "f5", "bfff", "ff"));
    assertArrayEquals(HEX.parseHex("bfff"), p.auxiliaryData(), "an indefinite map stays as sent");
  }

  @Test
  void refusesEachGrammarViolationWithItsDefect() {
    assertEquals(TxEnvelope.Defect.SIZE_MISMATCH, defect(cat("85", B, W, "f5", "f6")));
    assertEquals(TxEnvelope.Defect.SIZE_MISMATCH, defect(cat("82", B, W, "f6")));
    assertEquals(TxEnvelope.Defect.SIZE_MISMATCH, defect(cat("84", B, W, "f6", "f6")));
    assertEquals(TxEnvelope.Defect.SIZE_MISMATCH, defect(cat("83", B, W, "f5", "f6")));
    assertEquals(TxEnvelope.Defect.ENDED_BEFORE_AUX, defect(cat("9f", B, W, "ff")));
    assertEquals(TxEnvelope.Defect.ENDED_BEFORE_AUX, defect(cat("9f", B, W, "f5", "ff")));
    assertEquals(TxEnvelope.Defect.AUX_NOT_DATA, defect(cat("84", B, W, "f5", "f5")));
    assertEquals(TxEnvelope.Defect.AUX_NOT_DATA, defect(cat("9f", B, W, "f5", "f4", "ff")));
    assertEquals(TxEnvelope.Defect.AUX_NOT_DATA, defect(cat("83", B, W, "f7")));
    assertEquals(TxEnvelope.Defect.EXCESS_TERMS, defect(cat("9f", B, W, "f5", "f6", "f6", "ff")));
    assertEquals(TxEnvelope.Defect.EXCESS_TERMS, defect(cat("9f", B, W, "f5", "f6")));
    assertEquals(TxEnvelope.Defect.TRAILING_BYTES, defect(cat("9f", B, W, "f5", "f6", "ff00")));
    assertEquals(TxEnvelope.Defect.TRAILING_BYTES, defect(cat("84", B, W, "f5", "f6", "00")));
  }

  @Test
  void refusesInputThatIsNotAnArrayOrEndsEarly() {
    assertThrows(CborException.class, () -> TxEnvelope.read(HEX.parseHex(B)));
    assertThrows(CborException.class, () -> TxEnvelope.read(cat("83", B, W)));
    assertThrows(CborException.class, () -> TxEnvelope.read(cat("9f", B)));
  }

  @Test
  void encodesTheCanonicalUpstreamEnvelopes() {
    byte[] aux = HEX.parseHex("a0");
    assertArrayEquals(
        cat("84", B, W, "f5", "f6"),
        TxEnvelope.conway(HEX.parseHex(B), HEX.parseHex(W), true, null));
    assertArrayEquals(
        cat("84", B, W, "f4", "a0"),
        TxEnvelope.conway(HEX.parseHex(B), HEX.parseHex(W), false, aux));
    assertArrayEquals(
        cat("83", B, W, "f6"), TxEnvelope.dijkstra(HEX.parseHex(B), HEX.parseHex(W), null));
    assertArrayEquals(
        cat("83", B, W, "a0"), TxEnvelope.dijkstra(HEX.parseHex(B), HEX.parseHex(W), aux));
  }

  @Test
  void theCanonicalEnvelopeOfAnIndefiniteSubmissionReadsBackToTheSameParts() {
    byte[] submitted = cat("9f", B, W, "f5", "bfff", "ff");
    TxEnvelope.Parts p = TxEnvelope.read(submitted);
    TxEnvelope.Parts back =
        TxEnvelope.read(TxEnvelope.conway(p.body(), p.witnessSet(), p.valid(), p.auxiliaryData()));
    assertArrayEquals(p.body(), back.body());
    assertArrayEquals(p.witnessSet(), back.witnessSet());
    assertArrayEquals(p.auxiliaryData(), back.auxiliaryData());
    assertEquals(4, back.declared());
  }
}
