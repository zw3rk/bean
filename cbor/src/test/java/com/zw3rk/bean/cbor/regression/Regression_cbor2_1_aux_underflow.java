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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborUnderflowException;
import com.zw3rk.bean.cbor.TxEnvelope;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBOR2-1: {@code TxEnvelope.read} must let {@code CborUnderflowException} propagate when the
 * buffer is truncated at or inside the {@code auxiliary_data} slot.
 *
 * <p>The body and witness-set slots propagate truncation unwrapped, but the aux slot caught the
 * common superclass {@code CborException} and wrapped everything into {@code
 * Malformed(AUX_NOT_DATA)} — reporting a permanent wire defect for what is only an incomplete
 * prefix, and breaking {@code CborDecoder}'s incomplete-input contract (callers that wait for more
 * bytes on {@code CborUnderflowException} instead treat the peer as Byzantine).
 */
final class Regression_cbor2_1_aux_underflow {

  private static final HexFormat HEX = HexFormat.of();
  private static final String B = "a10000";
  private static final String W = "a0";

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  // ── Adversarial: fail pre-fix (Malformed), pass post-fix (CborUnderflowException) ──────

  @Test
  void truncatedMapInsideAuxSlotIsUnderflowDefinite() {
    // 83 B W a1 — definite envelope whose aux slot opens a map(1) with the key missing.
    assertThrows(CborUnderflowException.class, () -> TxEnvelope.read(cat("83", B, W, "a1")));
  }

  @Test
  void truncatedMapInsideAuxSlotIsUnderflowIndefinite() {
    // 9f B W f5 a1 — indefinite envelope with the flag, then a truncated aux map.
    assertThrows(CborUnderflowException.class, () -> TxEnvelope.read(cat("9f", B, W, "f5", "a1")));
  }

  // ── Positive controls: identical pre- and post-fix ──────────────────────────────────────

  @Test
  void genuinelyBadAuxDataIsStillMalformed() {
    // f5 is a well-formed item that is neither null nor auxiliary data.
    assertEquals(
        TxEnvelope.Defect.AUX_NOT_DATA,
        assertThrows(TxEnvelope.Malformed.class, () -> TxEnvelope.read(cat("84", B, W, "f5", "f5")))
            .defect());
  }

  @Test
  void nullAuxStillReads() {
    TxEnvelope.Parts p = TxEnvelope.read(cat("83", B, W, "f6"));
    assertNull(p.auxiliaryData());
    assertTrue(p.valid());
  }
}
