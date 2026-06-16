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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * BIP-340 Schnorr verification ({@link SchnorrBip340}, the BouncyCastle composition behind Plutus
 * {@code verifySchnorrSecp256k1Signature}) against the official {@code
 * bitcoin/bips} {@code bip-0340/test-vectors.csv}. The composition was "conformance-green" per the
 * crypto policy but had no asserting known-answer test of its own (only an indirect, non-asserting
 * one) — this is that test: the canonical positive vectors and the distinct negative failure modes
 * (off-curve / out-of-field pubkey, odd-Y R, non-curve sig[0:32], tampered signature).
 */
final class SchnorrBip340Test {

  private static byte[] h(String hex) {
    return HexFormat.of().parseHex(hex);
  }

  private static boolean verify(String pk, String msg, String sig) {
    return SchnorrBip340.verify(h(pk), h(msg), h(sig));
  }

  // The message shared by most vectors (index 1+).
  private static final String MSG = "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89";
  private static final String PK1 = "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659";
  private static final String SIG1 =
      "6896BD60EEAE296DB48A229FF71DFE071BDE413E6D43F917DC8DCF8C78DE3341"
          + "8906D11AC976ABCCB20B091292BFF4EA897EFCB639EA871CFA95F6DE339E4B0A";

  @Test
  void acceptsValidBip340Vectors() {
    // index 0: message all-zeros.
    assertTrue(
        verify(
            "F9308A019258C31049344F85F89D5229B531C845836F99B08601F113BCE036F9",
            "0000000000000000000000000000000000000000000000000000000000000000",
            "E907831F80848D1069A5371B402410364BDF1C5F8307B0084C55F1CE2DCA8215"
                + "25F66A4A85EA8B71E482A74F382D2CE5EBEEE8FDB2172F477DF4900D310536C0"),
        "BIP-340 vector 0");
    // index 1: the canonical example.
    assertTrue(verify(PK1, MSG, SIG1), "BIP-340 vector 1");
    // index 4: signature with leading-zero s bytes.
    assertTrue(
        verify(
            "D69C3509BB99E412E68B0FE8544E72837DFA30746D8BE2AA65975F29D22DC7B9",
            "4DF3C3F68FCC83B27E9D42C90431A72499F17875C81A599B566C9889B9696703",
            "00000000000000000000003B78CE563F89A0ED9414F5AA28AD0D96D6795F9C637"
                + "6AFB1548AF603B3EB45C9F8207DEE1060CB71C04E80F593060B07D28308D7F4"),
        "BIP-340 vector 4");
  }

  @Test
  void rejectsInvalidBip340Vectors() {
    // index 5: public key not on the curve.
    assertFalse(
        verify(
            "EEFDEA4CDB677750A420FEE807EACF21EB9898AE79B9768766E4FAA04A2D4A34",
            MSG,
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E177769"
                + "69E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B"),
        "vector 5: public key not on the curve");
    // index 6: has_even_y(R) is false.
    assertFalse(
        verify(
            PK1,
            MSG,
            "FFF97BD5755EEEA420453A14355235D382F6472F8568A18B2F057A1460297556"
                + "3CC27944640AC607CD107AE10923D9EF7A73C643E166BE5EBEAFA34B1AC553E2"),
        "vector 6: has_even_y(R) is false");
    // index 11: sig[0:32] is not an X coordinate on the curve.
    assertFalse(
        verify(
            PK1,
            MSG,
            "4A298DACAE57395A15D0795DDBFD1DCB564DA82B0F269BC70A74F8220429BA1D"
                + "69E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B"),
        "vector 11: sig[0:32] not an X coordinate on the curve");
    // index 14: public key X coordinate exceeds the field size.
    assertFalse(
        verify(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC30",
            MSG,
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E177769"
                + "69E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B"),
        "vector 14: public key exceeds the field size");
  }

  @Test
  void rejectsTamperedSignature() {
    // Vector 1 with its first nibble flipped must not verify.
    char[] c = SIG1.toCharArray();
    c[0] = (c[0] == '6') ? '7' : '6';
    assertFalse(SchnorrBip340.verify(h(PK1), h(MSG), h(new String(c))), "a tampered signature");
  }
}
