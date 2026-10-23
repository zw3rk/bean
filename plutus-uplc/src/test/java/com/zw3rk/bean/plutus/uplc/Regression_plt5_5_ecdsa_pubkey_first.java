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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.List;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECKeyGenerationParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.junit.jupiter.api.Test;

/**
 * Regression PLT5-5: {@code verifyEcdsaSecp256k1Signature} must validate the 33-byte compressed
 * public key point FIRST (script error on an invalid key), before inspecting the signature.
 *
 * <p>Bean previously checked the {@code r}/{@code s} range and the low-S rule first and returned
 * {@code False} for an out-of-range/high-S signature even when the key was not a curve point — the
 * Haskell CEK machine ({@code PlutusCore/Crypto/Secp256k1.hs:53-62}) aborts on the bad key (a
 * Phase-2 consensus split).
 */
class Regression_plt5_5_ecdsa_pubkey_first {

  private static final ECDomainParameters DOMAIN;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
  }

  private static UplcAst.Const evalEcdsa(byte[] pk, byte[] msg, byte[] sig) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.VERIFY_ECDSA_SECP256K1_SIGNATURE,
        List.of(
            new UplcAst.Const.ByteStringValue(pk),
            new UplcAst.Const.ByteStringValue(msg),
            new UplcAst.Const.ByteStringValue(sig)));
  }

  /** High-S signature bytes: {@code r = 1}, {@code s = N - 1} (in range, non-canonical). */
  private static byte[] highSSig() {
    byte[] sig = new byte[64];
    sig[31] = 0x01; // r = 1
    byte[] s = DOMAIN.getN().subtract(BigInteger.ONE).toByteArray();
    byte[] raw = s[0] == 0 ? java.util.Arrays.copyOfRange(s, 1, s.length) : s;
    System.arraycopy(raw, 0, sig, 64 - raw.length, raw.length); // s = N - 1
    return sig;
  }

  private static byte[] freshMessage() {
    byte[] msg = new byte[32];
    new SecureRandom().nextBytes(msg);
    return msg;
  }

  private static byte[] freshValidPubKey() {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    return ((ECPublicKeyParameters) kp.getPublic()).getQ().getEncoded(true);
  }

  /**
   * Invalid key (bad prefix) + high-S signature must abort (adversarial: bean previously returned
   * {@code False}).
   */
  @Test
  void invalidKeyWithHighSSignatureThrows() {
    byte[] badKey = new byte[33]; // 0x00 prefix: not a compressed-point header
    assertThrows(
        CekMachine.CekException.class,
        () -> evalEcdsa(badKey, freshMessage(), highSSig()),
        "an invalid public key must abort even with a would-be-False signature");
  }

  /**
   * Invalid key (valid prefix, x-coordinate off the curve) + high-S signature must abort
   * (adversarial).
   */
  @Test
  void offCurveKeyWithHighSSignatureThrows() {
    byte[] p = DOMAIN.getCurve().getField().getCharacteristic().toByteArray();
    byte[] x = p[0] == 0 ? java.util.Arrays.copyOfRange(p, 1, p.length) : p;
    byte[] badKey = new byte[33];
    badKey[0] = 0x02;
    System.arraycopy(x, 0, badKey, 1, 32); // x = p: not a field element, so not on the curve
    assertThrows(
        CekMachine.CekException.class, () -> evalEcdsa(badKey, freshMessage(), highSSig()));
  }

  /**
   * Invalid key + all-zero signature must abort (adversarial: the all-zero sig is otherwise a plain
   * {@code False}).
   */
  @Test
  void invalidKeyWithZeroSignatureThrows() {
    byte[] badKey = new byte[33];
    assertThrows(
        CekMachine.CekException.class, () -> evalEcdsa(badKey, freshMessage(), new byte[64]));
  }

  /** A valid key + high-S signature still evaluates to {@code False} (control). */
  @Test
  void validKeyWithHighSSignatureReturnsFalse() {
    assertEquals(
        new UplcAst.Const.BoolValue(false),
        evalEcdsa(freshValidPubKey(), freshMessage(), highSSig()));
  }

  /** A valid key + all-zero signature still evaluates to {@code False} (control). */
  @Test
  void validKeyWithZeroSignatureReturnsFalse() {
    assertEquals(
        new UplcAst.Const.BoolValue(false),
        evalEcdsa(freshValidPubKey(), freshMessage(), new byte[64]));
  }
}
