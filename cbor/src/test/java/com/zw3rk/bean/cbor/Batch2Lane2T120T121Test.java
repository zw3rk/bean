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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** T120 (indefinite byte strings without materialising) and T121 (Word64 ratio terms). */
final class Batch2Lane2T120T121Test {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] indefiniteByteString(byte[][] chunks) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x5F);
    for (byte[] c : chunks) {
      byte[] enc = new CborWriter().writeBytes(c).toByteArray();
      out.write(enc, 0, enc.length);
    }
    out.write(0xFF);
    return out.toByteArray();
  }

  private static byte[] metadataWithValue(byte[] valueEncoding) {
    // Map(1) { 0: <value> } = 0xA1 0x00 + value bytes.
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0xA1);
    out.write(0x00);
    out.write(valueEncoding, 0, valueEncoding.length);
    return out.toByteArray();
  }

  @Test
  void metadatumIndefiniteBytesOverLimitRejectedWithoutMaterialising() {
    byte[] value = indefiniteByteString(new byte[][] {filled(32, 0x11), filled(33, 0x22)});
    byte[] aux = metadataWithValue(value);
    CborReader r = new CborReader(MemorySegment.ofArray(aux));
    CborException e =
        assertThrows(
            CborException.class,
            () -> TxAuxDataGrammar.read(r, aux, TxEnvelope.DIJKSTRA_DECODER_VERSION));
    assertTrue(e.getMessage().contains("metadatum byte string"));
  }

  @Test
  void metadatumIndefiniteBytesAtLimitAccepted() {
    byte[] value = indefiniteByteString(new byte[][] {filled(32, 0x11), filled(32, 0x22)});
    byte[] aux = metadataWithValue(value);
    CborReader r = new CborReader(MemorySegment.ofArray(aux));
    assertDoesNotThrow(() -> TxAuxDataGrammar.read(r, aux, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  @Test
  void byteStringLengthWalksIndefiniteWithoutAllocating() {
    byte[] value = indefiniteByteString(new byte[][] {filled(32, 0x11), filled(33, 0x22)});
    CborReader r = new CborReader(MemorySegment.ofArray(value));
    assertEquals(65, r.readByteStringLength());
  }

  @Test
  void plutusIndefiniteBytesAcceptedFromVersion12() {
    byte[] script = indefiniteByteString(new byte[][] {filled(10, 0xAA), filled(10, 0xBB)});
    // Tag 259 over {2: [<script>]}: D9 01 03 A1 02 81 <script>.
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0xD9);
    out.write(0x01);
    out.write(0x03);
    out.write(0xA1);
    out.write(0x02);
    out.write(0x81);
    out.write(script, 0, script.length);
    byte[] aux = out.toByteArray();
    CborReader r = new CborReader(MemorySegment.ofArray(aux));
    assertDoesNotThrow(() -> TxAuxDataGrammar.read(r, aux, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  private static byte[] ratioUpdate(byte[] numeratorEncoding) {
    // {9: #6.30([<num>, 1])}: A1 09 D8 1E 82 <num> 01.
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0xA1);
    out.write(0x09);
    out.write(0xD8);
    out.write(0x1E);
    out.write(0x82);
    out.write(numeratorEncoding, 0, numeratorEncoding.length);
    out.write(0x01);
    return out.toByteArray();
  }

  private static List<String> readRatios(byte[] update) {
    List<String> seen = new ArrayList<>();
    CborReader r = new CborReader(MemorySegment.ofArray(update));
    PParamUpdateGrammar.read(
        r,
        PParamUpdateGrammar.Rules.DIJKSTRA,
        new PParamUpdateGrammar.Sink() {
          @Override
          public void ratio(long key, BigInteger numerator, BigInteger denominator) {
            seen.add(numerator + "/" + denominator);
          }
        });
    return seen;
  }

  @Test
  void ratioTermMaxWord64WithoutDecimalString() {
    // 2^64-1 = 0x1B FF FF FF FF FF FF FF FF.
    byte[] num = {
      (byte) 0x1B,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF,
      (byte) 0xFF
    };
    BigInteger twoPow64Minus1 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(List.of(twoPow64Minus1 + "/1"), readRatios(ratioUpdate(num)));
  }

  @Test
  void ratioTermMinNegativeWord64Boundary() {
    // 2^63 = 0x1B 80 00 00 00 00 00 00 00.
    byte[] num = {(byte) 0x1B, (byte) 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    assertEquals(List.of(BigInteger.ONE.shiftLeft(63) + "/1"), readRatios(ratioUpdate(num)));
  }
}
