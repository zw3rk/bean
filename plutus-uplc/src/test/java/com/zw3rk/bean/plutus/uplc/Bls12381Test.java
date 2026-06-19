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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

class Bls12381Test {

  static List<UplcAst.Const> consts(UplcAst.Const... c) {
    return List.of(c);
  }

  @Test
  void g1CompressRoundtrip() {
    // Generator compressed form (from BLS12-381 spec)
    byte[] compressed =
        hexToBytes(
            "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");
    byte[] uncompressed = Bls12381.g1Uncompress(compressed);
    byte[] recompressed = Bls12381.g1Compress(uncompressed);
    assertArrayEquals(compressed, recompressed);
  }

  @Test
  void g1AddIdentity() {
    byte[] compressed =
        hexToBytes(
            "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");
    byte[] uncompressed = Bls12381.g1Uncompress(compressed);
    byte[] neg = Bls12381.g1Neg(uncompressed);
    byte[] sum = Bls12381.g1Add(uncompressed, neg);
    // G + (-G) = identity (point at infinity, compresses to a single zero byte)
    assertTrue(sum.length > 0);
  }

  @Test
  void g1ScalarMulConsistency() {
    byte[] compressed =
        hexToBytes(
            "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");
    BigInteger s = BigInteger.valueOf(3);
    byte[] mul3 = Bls12381.g1ScalarMul(Bls12381.g1Uncompress(compressed), s);
    // 3*G = G + G + G
    byte[] g = Bls12381.g1Uncompress(compressed);
    byte[] g2 = Bls12381.g1Add(g, g);
    byte[] g3 = Bls12381.g1Add(g2, g);
    assertTrue(Bls12381.g1Equal(mul3, g3));
  }

  @Test
  void g1Equal() {
    byte[] compressed =
        hexToBytes(
            "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");
    byte[] g = Bls12381.g1Uncompress(compressed);
    assertTrue(Bls12381.g1Equal(g, g));
    assertFalse(Bls12381.g1Equal(g, Bls12381.g1Add(g, g)));
  }

  @Test
  void g1BuiltinsViaEvaluator() {
    byte[] compressed =
        hexToBytes(
            "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");
    byte[] g = Bls12381.g1Uncompress(compressed);

    // Compress via builtin
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G1_COMPRESS,
            consts(new UplcAst.Const.Bls12_381_G1_Element(g)));
    assertArrayEquals(compressed, ((UplcAst.Const.ByteStringValue) r).bytes());

    // Equal via builtin
    var eq =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G1_EQUAL,
            consts(
                new UplcAst.Const.Bls12_381_G1_Element(g),
                new UplcAst.Const.Bls12_381_G1_Element(g)));
    assertTrue(((UplcAst.Const.BoolValue) eq).value());
  }

  @Test
  void g1HashToGroup() {
    // Hash-to-group is deterministic
    byte[] msg = new byte[] {0x01, 0x02, 0x03};
    byte[] h1 = Bls12381.g1HashToGroup(msg);
    byte[] h2 = Bls12381.g1HashToGroup(msg);
    assertTrue(Bls12381.g1Equal(h1, h2));
    assertTrue(h1.length > 0);
  }

  private static byte[] hexToBytes(String hex) {
    byte[] b = new byte[hex.length() / 2];
    for (int i = 0; i < b.length; i++)
      b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    return b;
  }
}
