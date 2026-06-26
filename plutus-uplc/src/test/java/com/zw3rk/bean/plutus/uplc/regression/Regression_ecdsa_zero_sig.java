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

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.HexFormat;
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
 * Regression: {@code verifyEcdsaSecp256k1Signature} must return the boolean {@code False} (not
 * throw a script error) for a well-formed but non-verifying compact signature — including the
 * all-zero signature {@code r==0, s==0} that appears on-chain as an optional/threshold signature
 * slot.
 *
 * <p>The canonical Plutus denotation ({@code PlutusCore/Crypto/Secp256k1.hs}) and libsecp256k1
 * {@code ecdsa_signature_parse_compact} accept any {@code r,s} in {@code [0, N)} (parse succeeds),
 * and {@code verifyDSIGN = Left _ ⇒ False}. A script ERROR arises ONLY from a parse overflow
 * ({@code r >= N} or {@code s >= N}), a bad public-key encoding, or a message that is not exactly
 * 32 bytes.
 *
 * <p>Bean previously threw a {@code CekException} ("r out of range") when {@code r.signum() <= 0}
 * (i.e. {@code r == 0}), aborting the whole script. On-chain that false-rejected a tx the node
 * marked {@code is_valid=true}; in enforce mode a live follower would reject a valid block (61/61
 * preprod phase-2 soak failures shared this one cause). See
 * lode/research/crypto/ecdsa-verify-zero-sig-rca.md and tx {@code
 * 97b31e354e1946203be90ae78cc1cba21a70a5cbd7b39b6b82d273a98e323531}.
 */
class Regression_ecdsa_zero_sig {

  private static final ECDomainParameters DOMAIN;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
  }

  // The exact (pubKey, message) captured from the failing on-chain redeemer (RCA note). The
  // public key is a valid compressed secp256k1 point.
  private static final byte[] PUBKEY =
      HexFormat.of().parseHex("03128dce1f96967bb339202f6649cc7b3132585428a1d6f825349d8c98c656f707");
  private static final byte[] MESSAGE =
      HexFormat.of().parseHex("d3444c2dad5f0229ca3e517eddddc8f61f53e804d8a0edb42c2d7bdb5dd05c00");

  private static UplcAst.Const evalEcdsa(byte[] pk, byte[] msg, byte[] sig) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.VERIFY_ECDSA_SECP256K1_SIGNATURE,
        List.of(
            new UplcAst.Const.ByteStringValue(pk),
            new UplcAst.Const.ByteStringValue(msg),
            new UplcAst.Const.ByteStringValue(sig)));
  }

  /** The all-zero (r=0, s=0) compact signature: parseable, non-verifying ⇒ False (NOT a throw). */
  @Test
  void allZeroSignatureReturnsFalse() {
    byte[] allZeroSig = new byte[64]; // r=0, s=0
    UplcAst.Const result = evalEcdsa(PUBKEY, MESSAGE, allZeroSig);
    assertEquals(
        new UplcAst.Const.BoolValue(false),
        result,
        "an all-zero (r=0,s=0) signature must evaluate to False, not abort the script");
  }

  /** A non-zero but non-verifying in-range signature (r=1, s=1) ⇒ False (NOT a throw). */
  @Test
  void inRangeNonVerifyingSignatureReturnsFalse() {
    byte[] sig = new byte[64];
    sig[31] = 0x01; // r = 1
    sig[63] = 0x01; // s = 1
    UplcAst.Const result = evalEcdsa(PUBKEY, MESSAGE, sig);
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  /** {@code r >= N} (compact-parse overflow) ⇒ script ERROR (throw). */
  @Test
  void rOverflowThrows() {
    BigInteger n = DOMAIN.getN();
    byte[] rBytes = to32(n); // r = N (>= N)
    byte[] sig = new byte[64];
    System.arraycopy(rBytes, 0, sig, 0, 32);
    sig[63] = 0x01; // s = 1 (in range)
    assertThrows(RuntimeException.class, () -> evalEcdsa(PUBKEY, MESSAGE, sig));
  }

  /** {@code s >= N} (compact-parse overflow) ⇒ script ERROR (throw). */
  @Test
  void sOverflowThrows() {
    BigInteger n = DOMAIN.getN();
    byte[] sBytes = to32(n); // s = N (>= N)
    byte[] sig = new byte[64];
    sig[31] = 0x01; // r = 1 (in range)
    System.arraycopy(sBytes, 0, sig, 32, 32);
    assertThrows(RuntimeException.class, () -> evalEcdsa(PUBKEY, MESSAGE, sig));
  }

  /** A real, verifying low-S signature ⇒ True. */
  @Test
  void validSignatureReturnsTrue() {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] pubKey = pub.getQ().getEncoded(true); // 33B compressed
    byte[] msg = new byte[32];
    new SecureRandom().nextBytes(msg);

    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp.getPrivate());
    BigInteger[] sig = signer.generateSignature(msg);
    BigInteger r = sig[0];
    BigInteger s = sig[1];
    // Cardano / libsecp256k1 accept only canonical low-S; map a high-S to its low form.
    if (s.compareTo(DOMAIN.getN().shiftRight(1)) > 0) {
      s = DOMAIN.getN().subtract(s);
    }
    byte[] compact = new byte[64];
    byte[] rb = to32(r);
    byte[] sb = to32(s);
    System.arraycopy(rb, 0, compact, 0, 32);
    System.arraycopy(sb, 0, compact, 32, 32);

    UplcAst.Const result = evalEcdsa(pubKey, msg, compact);
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  /** A message that is not exactly 32 bytes ⇒ script ERROR (throw). */
  @Test
  void badMessageLengthThrows() {
    byte[] shortMsg = new byte[31];
    byte[] allZeroSig = new byte[64];
    assertThrows(RuntimeException.class, () -> evalEcdsa(PUBKEY, shortMsg, allZeroSig));
  }

  /** A bad / unparseable public-key encoding ⇒ script ERROR (throw). */
  @Test
  void badPubKeyThrows() {
    // 33 bytes with an invalid SEC1 point prefix (0x07 is not a valid compressed-point header),
    // so decodePoint cannot parse it at all — a bad-encoding error, not a non-verifying sig.
    byte[] badPubKey = new byte[33];
    badPubKey[0] = 0x07;
    java.util.Arrays.fill(badPubKey, 1, 33, (byte) 0x01);
    byte[] allZeroSig = new byte[64];
    assertThrows(RuntimeException.class, () -> evalEcdsa(badPubKey, MESSAGE, allZeroSig));
  }

  // ---------------------------------------------------------------------------------------------
  // Sibling verify builtins — same failure-semantics audit: a well-formed (correct-length) but
  // non-verifying signature must evaluate to False, not throw a script error. These were found
  // ALREADY CORRECT (they delegate to a boolean-returning verify and reserve throws for
  // wrong-length / unparseable inputs), so these cases guard against a regression toward the
  // ECDSA bug.
  // ---------------------------------------------------------------------------------------------

  /** Schnorr (BIP340): an all-zero 64-byte signature over a valid x-only key ⇒ False, not throw. */
  @Test
  void schnorrAllZeroSignatureReturnsFalse() {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    var pub = (ECPublicKeyParameters) kp.getPublic();
    byte[] compressed = pub.getQ().getEncoded(true); // 33B
    byte[] xOnly = new byte[32]; // BIP340 x-only (strip prefix)
    System.arraycopy(compressed, 1, xOnly, 0, 32);

    byte[] msg = new byte[32];
    new SecureRandom().nextBytes(msg);

    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.VERIFY_SCHNORR_SECP256K1_SIGNATURE,
            List.of(
                new UplcAst.Const.ByteStringValue(xOnly),
                new UplcAst.Const.ByteStringValue(msg),
                new UplcAst.Const.ByteStringValue(new byte[64])));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  /** Ed25519: an all-zero 64-byte signature over a valid key ⇒ False, not throw. */
  @Test
  void ed25519AllZeroSignatureReturnsFalse() {
    byte[] sk = new byte[32];
    new SecureRandom().nextBytes(sk);
    byte[] pk = com.zw3rk.bean.crypto.Ed25519.derivePublicKey(sk);
    byte[] msg = new byte[] {0x01, 0x02, 0x03};

    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
            List.of(
                new UplcAst.Const.ByteStringValue(pk),
                new UplcAst.Const.ByteStringValue(msg),
                new UplcAst.Const.ByteStringValue(new byte[64])));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  /** Left-pad a non-negative BigInteger to exactly 32 bytes (unsigned big-endian). */
  private static byte[] to32(BigInteger n) {
    byte[] b = n.toByteArray();
    byte[] out = new byte[32];
    if (b.length == 33 && b[0] == 0) { // strip sign byte
      System.arraycopy(b, 1, out, 0, 32);
    } else {
      System.arraycopy(b, 0, out, 32 - b.length, b.length);
    }
    return out;
  }
}
