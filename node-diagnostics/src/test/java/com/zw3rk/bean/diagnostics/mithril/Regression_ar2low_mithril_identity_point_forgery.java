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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The identity element must never reach a pairing on the Mithril path.
 *
 * <p>{@code g1Uncompress}/{@code g2Uncompress} check encoding, on-curve membership and prime-order
 * subgroup membership — and the point at infinity passes all three, because it <em>is</em> in the
 * subgroup. It has to be refused separately, and {@code MithrilBlsVerifier} was not refusing it
 * while {@code BlsVote.validG1}/{@code validG2} already did for the Leios path.
 *
 * <p>The consequence is not a corner case. {@code e(H(m), O) == e(O, g2) == 1} for every message, so
 * an identity verification key together with an identity signature made {@code finalVerify} accept
 * <b>any</b> message — a universal forgery against a component whose entire job is deciding whether
 * someone else's certificate is genuine.
 *
 * <p>This was found while re-verifying BEAN-AR-20260818-33, whose detail section claimed the Mithril
 * path was unaffected "because its DSTs are non-empty". {@code MithrilBlsVerifier} defines {@code
 * EMPTY_DST = new byte[0]} and hashes with it, so that premise was wrong — and following it up is
 * what surfaced this.
 */
final class Regression_ar2low_mithril_identity_point_forgery {

  private static final byte[] EMPTY_DST = new byte[0];

  private static byte[] msg(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  /** Compressed G1 identity: the ZCash infinity flag (0x40) plus the compression flag (0x80). */
  private static byte[] g1Identity() {
    byte[] p = new byte[48];
    p[0] = (byte) 0xc0;
    return p;
  }

  private static byte[] g2Identity() {
    byte[] p = new byte[96];
    p[0] = (byte) 0xc0;
    return p;
  }

  private static byte[] publicKey(BigInteger sk) {
    return Bls12381.g2Compress(Bls12381.g2ScalarMul(Bls12381.g2Generator(), sk));
  }

  private static byte[] sign(BigInteger sk, byte[] message) {
    return Bls12381.g1Compress(
        Bls12381.g1ScalarMul(Bls12381.g1HashToGroup(message, EMPTY_DST), sk));
  }

  @Test
  void anIdentityKeyAndIdentitySignatureMustNotVerifyEveryMessage() {
    // The universal forgery itself. Two unrelated messages, to make the point that the accepting
    // verdict had nothing to do with either of them.
    assertFalse(
        MithrilBlsVerifier.verify(g1Identity(), g2Identity(), msg("any message at all")),
        "identity signature under an identity key must not verify");
    assertFalse(
        MithrilBlsVerifier.verify(g1Identity(), g2Identity(), msg("a completely different one")),
        "…nor any other message: e(H(m), O) == e(O, g2) == 1 regardless of m, which is what makes"
            + " this a universal forgery rather than one bad signature");
  }

  @Test
  void anIdentityHalfMustNotVerifyAgainstAGenuineHalf() {
    BigInteger sk = BigInteger.valueOf(0x5eed);
    byte[] message = msg("a real mithril message");

    assertFalse(
        MithrilBlsVerifier.verify(sign(sk, message), g2Identity(), message),
        "a genuine signature must not verify under an identity key");
    assertFalse(
        MithrilBlsVerifier.verify(g1Identity(), publicKey(sk), message),
        "an identity signature must not verify under a genuine key");
  }

  @Test
  void anIdentityContributorMustNotBeAcceptedInAnAggregate() {
    // verifyAggregate has the same shape, including its size==1 shortcut, so both arms are pinned.
    byte[] message = msg("an aggregate message");

    assertFalse(
        MithrilBlsVerifier.verifyAggregate(
            message, List.of(g2Identity()), List.of(g1Identity())),
        "the single-contributor arm must refuse the identity");

    BigInteger sk = BigInteger.valueOf(0x1234);
    assertFalse(
        MithrilBlsVerifier.verifyAggregate(
            message,
            List.of(publicKey(sk), g2Identity()),
            List.of(sign(sk, message), g1Identity())),
        "and one identity contributor must sink the aggregate, even beside a genuine signer");
  }

  @Test
  void genuineSignaturesStillVerify() {
    // The over-rejection control. Refusing the identity must not cost a single honest verdict —
    // otherwise this "fix" would make the verifier reject real Mithril certificates.
    BigInteger sk = BigInteger.valueOf(0xabcd);
    byte[] message = msg("a genuine mithril message");
    assertTrue(
        MithrilBlsVerifier.verify(sign(sk, message), publicKey(sk), message),
        "a real signature under a real key must still verify");

    BigInteger other = BigInteger.valueOf(0xbeef);
    assertTrue(
        MithrilBlsVerifier.verifyAggregate(
            message,
            List.of(publicKey(sk), publicKey(other)),
            List.of(sign(sk, message), sign(other, message))),
        "and a genuine two-signer aggregate must still verify");
  }
}
