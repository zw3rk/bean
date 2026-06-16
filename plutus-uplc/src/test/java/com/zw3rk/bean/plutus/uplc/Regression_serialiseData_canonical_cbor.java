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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code serialiseData} must produce the CANONICAL Plutus {@code Data} encoding ({@code
 * PlutusCore.Data.encodeData}), not bean's stored CBOR. bean stores Constr field arrays with a
 * DEFINITE length (e.g. {@code 0x82}) and empty {@code List}s as {@code 0x9f 0xff}, but Plutus
 * encodes a NON-EMPTY Constr/List array as INDEFINITE ({@code 0x9f … 0xff}) and an EMPTY one as
 * {@code 0x80}. Returning the stored bytes made {@code blake2b256(serialiseData d)} diverge from
 * the node, so a hash-checking validator hit {@code error} where the chain accepted the tx — the
 * self-inflicted phase-2 divergence on mint tx {@code 26fe5318…} (bean reached {@code Encountered
 * error term} in counting mode; the canonical evaluator succeeded on the same script + context).
 *
 * <p>Golden encodings are derived directly from {@code PlutusCore.Data.encodeData} (upstream {@code
 * IntersectMBO/plutus@252301c}). See lode/research/plutus/phase2-live-differential.md.
 */
final class Regression_serialiseData_canonical_cbor {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static String serialise(byte[] dataCbor) {
    UplcAst.Const r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(dataCbor)));
    return HEX.formatHex(((UplcAst.Const.ByteStringValue) r).bytes());
  }

  // ---- the bug: NON-canonical stored CBOR must serialise to the CANONICAL form ----

  @Test
  void definiteConstrArrayReEncodesToIndefinite() {
    // Constr 0 [I 0]: bean stores DEFINITE 0x81; canonical is INDEFINITE 0x9f..0xff.
    assertEquals("d8799f00ff", serialise(hex("d8798100")));
    // Constr 1 [I 0, I 1]: definite 0x82 -> indefinite.
    assertEquals("d87a9f0001ff", serialise(hex("d87a820001")));
  }

  @Test
  void emptyListReEncodesToDefiniteEmptyArray() {
    // List []: bean stores indefinite-empty 0x9f 0xff; canonical is 0x80.
    assertEquals("80", serialise(hex("9fff")));
  }

  @Test
  void thirtyTwoByteHashConstrMatchesNode() {
    // The 26fe5318 shape: Constr 0 [B <32-byte hash>, B ""]. Stored DEFINITE; canonical INDEFINITE.
    String h = "c8227276b6f941ed7d0c4e66cf9ed8fd1b212fc8227276b6f941ed7d0c4e66cf"; // 32 bytes
    byte[] definite = hex("d87982" + "5820" + h + "40"); // Constr0 [B(32), B("")] definite
    assertEquals("d8799f" + "5820" + h + "40" + "ff", serialise(definite));
  }

  // ---- positive: already-canonical Data is unchanged (idempotent) ----

  @Test
  void canonicalFormsAreIdempotent() {
    String[] canonical = {
      "d87980", // Constr 0 []
      "d8799f00ff", // Constr 0 [I 0]
      "d87a9f0001ff", // Constr 1 [I 0, I 1]
      "80", // List []
      "9f0102ff", // List [I 1, I 2]
      "a10040", // Map {I 0 -> B ""}  (definite map)
      "00", // I 0
      "1903e8", // I 1000
      "c249010000000000000000", // I 2^64  (tag-2 bignum, 9-byte chunk)
    };
    for (String c : canonical) {
      assertEquals(c, serialise(hex(c)), "must be idempotent on canonical input: " + c);
    }
  }

  // ---- edge: byte strings > 64 are emitted as indefinite 64-byte chunks ----

  @Test
  void byteStringOver64BytesChunks() {
    byte[] bytes = new byte[65];
    java.util.Arrays.fill(bytes, (byte) 0xAB);
    String b64 = HEX.formatHex(java.util.Arrays.copyOf(bytes, 64));
    byte[] definiteBs = hex("5841" + HEX.formatHex(bytes)); // major-2, length 65
    // canonical: 0x5f, chunk(64), chunk(1), 0xff
    assertEquals("5f" + "5840" + b64 + "41ab" + "ff", serialise(definiteBs));
  }

  @Test
  void nestedConstrCanonicalisesRecursively() {
    // Constr 0 [ Constr 1 [I 7] ] : both Constr arrays become indefinite.
    // inner definite: d87a8107 ; outer definite: d87981 d87a8107
    assertEquals("d8799f" + "d87a9f07ff" + "ff", serialise(hex("d87981d87a8107")));
  }
}
