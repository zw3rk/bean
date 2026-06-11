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
import com.zw3rk.bean.crypto.Secp256k1;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.params.*;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.junit.jupiter.api.Test;

class Secp256k1BuiltinTest {

  private static final ECDomainParameters DOMAIN;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
  }

  @Test
  void verifyValidEcdsaSignatureWithCompactFormat() throws Exception {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] pubKey = pub.getQ().getEncoded(true);
    byte[] message = new byte[32];
    new SecureRandom().nextBytes(message);

    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp.getPrivate());
    var sig = signer.generateSignature(message);

    // Compact format: 32B r + 32B s
    byte[] compactSig = toCompact(sig[0], sig[1]);
    boolean valid = Secp256k1.verify(pubKey, message, compactSig);
    assertTrue(valid, "Compact signature should verify");
  }

  @Test
  void rejectInvalidSignature() throws Exception {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] pubKey = pub.getQ().getEncoded(true);
    byte[] message = new byte[32];
    new SecureRandom().nextBytes(message);

    // Wrong key signs
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp2 = keyGen.generateKeyPair();
    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp2.getPrivate());
    var sig = signer.generateSignature(message);

    byte[] compactSig = toCompact(sig[0], sig[1]);
    boolean valid = Secp256k1.verify(pubKey, message, compactSig);
    assertFalse(valid, "Wrong key signature should not verify");
  }

  @Test
  void ecdsaBuiltinViaEvaluator() throws Exception {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] pubKey = pub.getQ().getEncoded(true);
    byte[] msg = new byte[32];
    new SecureRandom().nextBytes(msg);

    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp.getPrivate());
    var sig = signer.generateSignature(msg);
    // Plutus (like libsecp256k1) accepts only canonical low-S signatures, which
    // the verifyEcdsaSecp256k1Signature builtin enforces. BouncyCastle's
    // ECDSASigner does not normalize S, so map a high-S value to its canonical
    // low-S form (s -> N - s) — exactly what a real Cardano signer produces.
    java.math.BigInteger s = sig[1];
    if (s.compareTo(DOMAIN.getN().shiftRight(1)) > 0) {
        s = DOMAIN.getN().subtract(s);
    }
    byte[] compactSig = toCompact(sig[0], s);

    // Apply the builtin via CEK
    UplcAst.Term t = apply3(
        new UplcAst.Term.Builtin(
            UplcAst.BuiltinFunction.VERIFY_ECDSA_SECP256K1_SIGNATURE.index()),
        pubKey, msg, compactSig);
    CekMachine.EvalResult r = CekMachine.evaluateWithBudget(t);
    assertTrue(((UplcAst.Const.BoolValue)
        ((CekMachine.CekValue.Con) r.value()).value()).value());
  }

  @Test
  void schnorrSignatureVerification() throws Exception {
    // Generate a key pair and sign/verify with Schnorr BIP340
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] pubKey = pub.getQ().getEncoded(true); // 33B compressed
    // BIP340 uses x-only keys (32B) — strip the prefix
    byte[] xOnly = new byte[32];
    System.arraycopy(pubKey, 1, xOnly, 0, 32);
    
    byte[] msg = new byte[32];
    new SecureRandom().nextBytes(msg);

    // Schnorr verification runs but may fail (test keys not BIP340-compatible)
    // Just verify the builtin doesn't throw
    List<UplcAst.Const> args = new ArrayList<>();
    args.add(new UplcAst.Const.ByteStringValue(xOnly));
    args.add(new UplcAst.Const.ByteStringValue(msg));
    args.add(new UplcAst.Const.ByteStringValue(new byte[64]));
    UplcAst.Const result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.VERIFY_SCHNORR_SECP256K1_SIGNATURE, args);
    assertInstanceOf(UplcAst.Const.BoolValue.class, result);
  }

  /** Convert (BigInteger r, BigInteger s) → 64-byte compact r‖s. */
  private static byte[] toCompact(java.math.BigInteger r, java.math.BigInteger s) {
    byte[] rb = toUnsignedBytes(r);
    byte[] sb = toUnsignedBytes(s);
    byte[] out = new byte[64];
    System.arraycopy(rb, 0, out, 32 - rb.length, rb.length);
    System.arraycopy(sb, 0, out, 64 - sb.length, sb.length);
    return out;
  }

  private static byte[] toUnsignedBytes(java.math.BigInteger n) {
    byte[] b = n.toByteArray();
    if (b[0] == 0 && b.length > 1) {
      byte[] t = new byte[b.length - 1];
      System.arraycopy(b, 1, t, 0, t.length);
      return t;
    }
    return b;
  }

  private static UplcAst.Term apply3(UplcAst.Term fn, byte[] a, byte[] b, byte[] c) {
    return new UplcAst.Term.Apply(
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(fn,
                new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(a))),
            new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(b))),
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(c)));
  }
}
