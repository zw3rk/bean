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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.List;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECKeyGenerationParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.junit.jupiter.api.Test;

/**
 * Regression: {@code verifyEcdsaSecp256k1Signature} must accept ONLY a 33-byte compressed
 * verification key. A 65-byte uncompressed {@code 0x04 ‖ x ‖ y} key is a bad public-key encoding and
 * must raise a script error, not verify.
 *
 * <p>Upstream pins the ECDSA verification key to exactly {@code SECP256K1_ECDSA_PUBKEY_BYTES = 33}:
 * {@code rawDeserialiseVerKeyDSIGN} runs {@code psbFromByteStringCheck} against that width, so a
 * 65-byte key fails to deserialise and the builtin raises a script ERROR. (Compare {@link
 * Regression_ecdsa_zero_sig}, which pins the other half of the accept set: a well-formed but
 * non-verifying signature is the boolean False, and an error arises only from a parse overflow, a bad
 * public-key encoding, or a non-32-byte message.)
 *
 * <p>Bean accepted 65 bytes: the builtin never checked the key length and {@code
 * Secp256k1.ensureUncompressed} decompressed or passed through both widths. A script supplying a
 * valid uncompressed key with a matching low-S signature therefore evaluated to True on bean and
 * raised a script error on every other node — bean computed {@code is_valid=true} for a transaction
 * the network phase-2-rejects, an attacker-controlled accept-set split reachable from any Plutus
 * script since Vasil. The sibling Schnorr builtin was never affected: it enforces a 32-byte x-only
 * key.
 */
class Regression_ecdsa_uncompressed_pubkey {

  private static final ECDomainParameters DOMAIN;
  private static final BigInteger N;
  private static final BigInteger N_HALF;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
    N = DOMAIN.getN();
    N_HALF = N.shiftRight(1);
  }

  /** A compressed (33-byte) key, its uncompressed (65-byte) twin, a message, and a low-S sig. */
  private record Fixture(byte[] compressed, byte[] uncompressed, byte[] message, byte[] signature) {}

  private static Fixture fresh() {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var q = ((ECPublicKeyParameters) kp.getPublic()).getQ();
    byte[] message = new byte[32];
    new SecureRandom().nextBytes(message);
    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp.getPrivate());
    BigInteger[] sig = signer.generateSignature(message);
    BigInteger s = sig[1];
    // Normalise to low-S, as a real Cardano signer emits.
    BigInteger sLow = s.compareTo(N_HALF) > 0 ? N.subtract(s) : s;
    byte[] compact = new byte[64];
    byte[] r = unsigned32(sig[0]);
    byte[] sBytes = unsigned32(sLow);
    System.arraycopy(r, 0, compact, 0, 32);
    System.arraycopy(sBytes, 0, compact, 32, 32);
    return new Fixture(q.getEncoded(true), q.getEncoded(false), message, compact);
  }

  private static byte[] unsigned32(BigInteger v) {
    byte[] raw = v.toByteArray();
    byte[] out = new byte[32];
    if (raw.length <= 32) {
      System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
    } else {
      // A leading sign byte from toByteArray().
      System.arraycopy(raw, raw.length - 32, out, 0, 32);
    }
    return out;
  }

  private static UplcAst.Const evalEcdsa(byte[] pk, byte[] msg, byte[] sig) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.VERIFY_ECDSA_SECP256K1_SIGNATURE,
        List.of(
            new UplcAst.Const.ByteStringValue(pk),
            new UplcAst.Const.ByteStringValue(msg),
            new UplcAst.Const.ByteStringValue(sig)));
  }

  /** The supported form: a 33-byte compressed key with a matching low-S signature verifies. */
  @Test
  void compressed33ByteKeyVerifies() {
    Fixture f = fresh();
    assertEquals(33, f.compressed().length, "fixture sanity: compressed key is 33 bytes");
    assertEquals(
        new UplcAst.Const.BoolValue(true),
        evalEcdsa(f.compressed(), f.message(), f.signature()),
        "a 33-byte compressed key with a valid low-S signature must verify");
  }

  /**
   * The divergence: the SAME key in uncompressed form, with the SAME valid signature, must raise a
   * script error rather than verifying.
   */
  @Test
  void uncompressed65ByteKeyIsAScriptError() {
    Fixture f = fresh();
    assertEquals(65, f.uncompressed().length, "fixture sanity: uncompressed key is 65 bytes");
    assertTrue(f.uncompressed()[0] == 0x04, "fixture sanity: uncompressed keys start with 0x04");
    assertThrows(
        CekMachine.CekException.class,
        () -> evalEcdsa(f.uncompressed(), f.message(), f.signature()),
        "a 65-byte uncompressed key is a bad public-key encoding upstream and must be a script"
            + " error, not a successful verification");
  }

  /** Any other width is equally a bad encoding. */
  @Test
  void otherKeyWidthsAreScriptErrors() {
    Fixture f = fresh();
    for (int width : new int[] {0, 1, 32, 34, 64, 66}) {
      byte[] wrong = new byte[width];
      if (width > 0) {
        // Give it a plausible compressed-form prefix so only the length can be at fault.
        wrong[0] = 0x02;
      }
      assertThrows(
          CekMachine.CekException.class,
          () -> evalEcdsa(wrong, f.message(), f.signature()),
          "a " + width + "-byte ECDSA verification key must be a script error");
    }
  }
}
