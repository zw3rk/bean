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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * BLS (blst) <b>aggregation + subgroup/identity/rogue-key hardening</b> for {@link BlsVote}, on the
 * real Leios vote path ({@link BlsVote#signLeios}/{@link BlsVote#verifyLeios}/{@link
 * BlsVote#fastAggregateVerifyLeios}, the election id as the augmentation). The basic sign/verify
 * and proof-of-possession round trips live in {@code BlsLeiosVoteTest} and {@code BlsCertFaTest};
 * this suite focuses on the same-message aggregation homomorphism that makes Leios certificates
 * compact, and on the adversarial points (identity, off-subgroup, rogue keys) the pairing alone
 * would accept.
 */
final class BlsVoteTest {

  /** A fixed augmentation (the role of the election id) for the aggregate-path tests. */
  private static final byte[] EID = "leios-election".getBytes(StandardCharsets.UTF_8);

  private static byte[] msg(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void aggregateSignaturesOverSameMessageVerifyAsQuorum() {
    // The Leios committee scenario: many members BLS-sign the same (eid, eb_hash) message; their
    // signatures aggregate to one G1 point, their keys to one G2 point, and the pair verifies.
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.signLeios(sk, EID, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    assertEquals(BlsVote.SIGNATURE_SIZE, aggSig.length);
    assertTrue(BlsVote.fastAggregateVerifyLeios(pks, EID, m, aggSig));
  }

  @Test
  void aggregateVerifyFailsIfASignerIsMissingFromTheKeySet() {
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.signLeios(sk, EID, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    // Drop one public key: the aggregate key no longer matches the aggregate signature.
    pks.remove(0);
    assertFalse(BlsVote.fastAggregateVerifyLeios(pks, EID, m, aggSig));
  }

  @Test
  void aggregateVerifyFailsOnTamperedSignature() {
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.signLeios(sk, EID, m));
    }
    // Replace one signer's signature with a signature over a different message.
    sigs.set(
        0, BlsVote.signLeios(BlsVote.secretKeyFromSeed(msg("committee-0")), EID, msg("other")));
    assertFalse(BlsVote.fastAggregateVerifyLeios(pks, EID, m, BlsVote.aggregateSignatures(sigs)));
  }

  @Test
  void fastAggregateVerifyRejectsEmptyKeySet() {
    assertFalse(
        BlsVote.fastAggregateVerifyLeios(
            List.of(), EID, msg("m"), new byte[BlsVote.SIGNATURE_SIZE]));
  }

  @Test
  void aggregateEmptyThrows() {
    assertThrows(IllegalArgumentException.class, () -> BlsVote.aggregateSignatures(List.of()));
    assertThrows(IllegalArgumentException.class, () -> BlsVote.aggregatePublicKeys(List.of()));
  }

  // ---- subgroup / identity / rogue-point hardening (security review) ----------------------------
  //
  // Verification must reject points that are not in the prime-order subgroup, and the identity
  // (point at infinity). The on-curve-only pairing path would otherwise accept them — the off-
  // subgroup rejection is delegated to Bls12381.g1Uncompress/g2Uncompress (the P1_IN_G1/P2_IN_G2
  // check), which the fused checkedG1Affine/checkedG2Affine paths perform; these tests cover the
  // identity element (a concrete forgery), rogue keys that sum to the identity, and malformed
  // encodings.

  /** blst-compressed point at infinity: compression flag (0x80) + infinity flag (0x40), x = 0. */
  private static byte[] g1Identity() {
    byte[] p = new byte[BlsVote.SIGNATURE_SIZE];
    p[0] = (byte) 0xc0;
    return p;
  }

  private static byte[] g2Identity() {
    byte[] p = new byte[BlsVote.PUBLIC_KEY_SIZE];
    p[0] = (byte) 0xc0;
    return p;
  }

  @Test
  void verifyRejectsTheIdentityPointForgery() {
    // Before hardening, verify(identity_pk, ANY message, identity_sig) returned TRUE — a universal
    // forgery, since e(H(m), O) == e(O, g2) == 1 for every message. It must now be rejected.
    byte[] m = msg("any message at all");
    assertFalse(
        BlsVote.verifyLeios(g2Identity(), EID, m, g1Identity()),
        "identity pk + identity sig must not verify");

    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] sig = BlsVote.signLeios(sk, EID, m);
    assertFalse(
        BlsVote.verifyLeios(g2Identity(), EID, m, sig), "identity pk must not verify a real sig");
    assertFalse(
        BlsVote.verifyLeios(pk, EID, m, g1Identity()),
        "identity sig must not verify under a real key");
  }

  @Test
  void verifyProofOfPossessionRejectsIdentity() {
    // A 96-byte PoP of two identity points under the identity key must not verify.
    byte[] identityPop = new byte[2 * BlsVote.SIGNATURE_SIZE];
    System.arraycopy(g1Identity(), 0, identityPop, 0, BlsVote.SIGNATURE_SIZE);
    System.arraycopy(g1Identity(), 0, identityPop, BlsVote.SIGNATURE_SIZE, BlsVote.SIGNATURE_SIZE);
    assertFalse(BlsVote.verifyLeiosPop(g2Identity(), identityPop));
  }

  @Test
  void verifyProofOfPossessionReturnsFalseForNullInputsInsteadOfThrowing() {
    // verifyLeiosPop read `pop.length` OUTSIDE its try, so a null proof escaped as an NPE from a
    // method documented "never throws" — alone among the verifiers here (verifyPossessionProof,
    // verifyLeios, verifyDemoVote and verifyCertFa all return false). Its callers are registration
    // paths (LeiosVotingKey), where a missing proof is a rejected registration, not a crash.
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-pop"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.makeLeiosPop(sk, pk);
    assertTrue(BlsVote.verifyLeiosPop(pk, pop), "the genuine proof of possession still verifies");
    assertFalse(BlsVote.verifyLeiosPop(pk, null), "a null proof is invalid, not an exception");
    assertFalse(BlsVote.verifyLeiosPop(null, pop), "a null key is invalid, not an exception");
    assertFalse(BlsVote.verifyLeiosPop(null, null));
    assertFalse(
        BlsVote.verifyLeiosPop(new byte[BlsVote.PUBLIC_KEY_SIZE - 1], pop),
        "a short key is invalid");
  }

  @Test
  void verifyRejectsWrongLengthPublicKey() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] m = msg("m");
    byte[] sig = BlsVote.signLeios(sk, EID, m);
    assertFalse(BlsVote.verifyLeios(new byte[BlsVote.PUBLIC_KEY_SIZE - 1], EID, m, sig));
    assertFalse(BlsVote.verifyLeios(new byte[BlsVote.PUBLIC_KEY_SIZE + 1], EID, m, sig));
  }

  @Test
  void aggregateRejectsAnIdentityComponent() {
    byte[] realSig = BlsVote.signLeios(BlsVote.secretKeyFromSeed(msg("c-0")), EID, msg("m"));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.aggregateSignatures(List.of(realSig, g1Identity())));
    byte[] realPk = BlsVote.publicKey(BlsVote.secretKeyFromSeed(msg("c-0")));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.aggregatePublicKeys(List.of(realPk, g2Identity())));
  }

  @Test
  void aggregateSignaturesReturnsNullWhenInputsCancelToIdentity() {
    // CRY33-1 (−): two valid non-identity signatures summing to the identity must report null
    // (upstream blsAggregate answers Nothing), not the compressed infinity.
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("cry33-1"));
    byte[] m = msg("m");
    byte[] sig = BlsVote.signLeios(sk, EID, m);
    byte[] neg = BlsVote.signLeios(BlsVote.GROUP_ORDER.subtract(sk), EID, m);
    assertNull(
        BlsVote.aggregateSignatures(List.of(sig, neg)),
        "[sig, -sig] cancels to the identity point");
  }

  @Test
  void aggregatePublicKeysReturnsNullWhenInputsCancelToIdentity() {
    // CRY33-1 (−): same for G2 public keys.
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("cry33-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] negPk = BlsVote.publicKey(BlsVote.GROUP_ORDER.subtract(sk));
    assertNull(
        BlsVote.aggregatePublicKeys(List.of(pk, negPk)), "[pk, -pk] cancels to the identity point");
  }

  @Test
  void nonCancelingPairsStillAggregate() {
    // CRY33-1 (+): distinct inputs that do not cancel aggregate to a usable non-null point.
    BigInteger sk0 = BlsVote.secretKeyFromSeed(msg("cry33-1-a"));
    BigInteger sk1 = BlsVote.secretKeyFromSeed(msg("cry33-1-b"));
    byte[] m = msg("m");
    byte[] aggSig =
        BlsVote.aggregateSignatures(
            List.of(BlsVote.signLeios(sk0, EID, m), BlsVote.signLeios(sk1, EID, m)));
    assertNotNull(aggSig, "non-canceling signatures aggregate");
    assertTrue(
        BlsVote.fastAggregateVerifyLeios(
            List.of(BlsVote.publicKey(sk0), BlsVote.publicKey(sk1)), EID, m, aggSig),
        "the non-canceling aggregate verifies under the aggregated keys");
    assertNotNull(
        BlsVote.aggregatePublicKeys(List.of(BlsVote.publicKey(sk0), BlsVote.publicKey(sk1))),
        "non-canceling public keys aggregate");
  }

  @Test
  void fastAggregateVerifyRejectsIdentityInTheKeySet() {
    byte[] m = msg("slot=1|eb=00");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("c-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.signLeios(sk, EID, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    pks.add(g2Identity()); // a rogue identity key smuggled into the committee key set
    assertFalse(BlsVote.fastAggregateVerifyLeios(pks, EID, m, aggSig));
  }

  @Test
  void fastAggregateVerifyRejectsRogueKeysSummingToIdentity() {
    // pk and -pk are each a valid subgroup point, but their aggregate is the identity — which the
    // verify path must reject (an aggregate public key of the point at infinity).
    byte[] m = msg("m");
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] negPk = Bls12381.g2Neg(pk);
    byte[] sig = BlsVote.signLeios(sk, EID, m);
    assertFalse(BlsVote.fastAggregateVerifyLeios(List.of(pk, negPk), EID, m, sig));
  }
}
