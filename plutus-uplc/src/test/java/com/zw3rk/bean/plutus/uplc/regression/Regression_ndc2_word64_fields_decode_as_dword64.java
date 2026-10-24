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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 (review round 2): a flat {@code Word64} field — a de Bruijn index ({@code Index = Word64},
 * plutus {@code 48e9bf08f4} {@code PlutusCore/DeBruijn/Internal.hs:102}) or a Constr tag — is read
 * by upstream's {@code dWord64} ({@code plutus-core/flat/src/PlutusCore/Flat/Decoder/Strict.hs:
 * 165-183}): nine {@code wordStep}s and a {@code lastStep 63} ({@code :228-239}). The tenth chunk
 * must be the last and may carry only bit 63.
 *
 * <p>Before the fix {@code FlatReader.readNaturalWord64} read any number of chunks and checked only
 * {@code bitLength() <= 64}, so the value 1 written as eleven zero-padded chunks ({@code 80 80 80
 * 80 80 80 80 80 80 80 01}) decoded in bean while {@code deserialiseScript} refuses it. Script
 * well-formedness (UTXOW {@code MalformedScriptWitnesses} / {@code MalformedReferenceScripts}) then
 * called such a script well-formed: a redeemer-less transaction whose output {@code scriptRef}
 * carried it was admitted and forgeable by bean and refused by every stock node — the forge
 * divergence class NDC-2 exists to close.
 */
final class Regression_ndc2_word64_fields_decode_as_dword64 {

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class Bits {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int cur;
    private int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.write(cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
    }

    /** {@code value} in exactly {@code chunks} 7-bit chunks, least significant first. */
    void chunks(BigInteger value, int chunks) {
      BigInteger v = value;
      for (int i = 0; i < chunks; i++) {
        bit(i + 1 < chunks ? 1 : 0);
        bits(v.and(BigInteger.valueOf(0x7f)).intValue(), 7);
        v = v.shiftRight(7);
      }
    }

    byte[] finish() {
      while (n != 7) {
        bit(0);
      }
      bit(1);
      return out.toByteArray();
    }
  }

  /** {@code (program 1.0.0 (var <index>))} with the index in exactly {@code chunks} chunks. */
  private static byte[] var(BigInteger index, int chunks) {
    Bits w = new Bits();
    w.chunks(BigInteger.ONE, 1);
    w.chunks(BigInteger.ZERO, 1);
    w.chunks(BigInteger.ZERO, 1);
    w.bits(0, 4);
    w.chunks(index, chunks);
    return w.finish();
  }

  private static UplcAst.Program decode(byte[] bytes) {
    return UplcFlatDecoder.decode(bytes, PlutusLanguage.PLUTUS_V3, 10);
  }

  @Test
  void theReviewsElevenChunkEncodingOfOneIsUndecodable() {
    // 80 80 80 80 80 80 80 80 80 80 01 for the value 1: ten continued zero chunks, then 1.
    byte[] bytes = var(BigInteger.ONE, 11);
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> decode(bytes));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
    // The ungated tooling path refuses it as well: the decoder has one rule.
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(bytes));
  }

  @Test
  void tenChunksAreTheMostAndTheTenthMayCarryOnlyBitSixtyThree() {
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1)),
        assertDoesNotThrow(() -> decode(var(BigInteger.ONE, 10))).term());
    BigInteger two63 = BigInteger.ONE.shiftLeft(63);
    assertThrows(UplcFlatDecoder.FreeVariableException.class, () -> decode(var(two63, 10)));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> decode(var(BigInteger.ONE.shiftLeft(64), 10)));
    assertFalse(e instanceof UplcFlatDecoder.Phase2DecodeFailure, e.toString());
  }

  @Test
  void aMinimalEncodingIsUnchanged() {
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.deBruijn(300)),
        assertDoesNotThrow(() -> decode(var(BigInteger.valueOf(300), 2))).term());
  }
}
