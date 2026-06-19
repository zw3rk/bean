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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Real BLS (blst) tests for {@link BlsVote} — the Leios vote/certificate signature scheme.
 * Exercises sign/verify, the same-message aggregation homomorphism that makes Leios certificates
 * compact, and proof-of-possession, plus the adversarial negatives. Runs with native access enabled
 * (crypto-ffi-sodium build).
 */
final class BlsVoteTest {

  private static byte[] msg(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void signThenVerifyRoundTrips() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] m = msg("slot=42|eb=abcd");
    byte[] sig = BlsVote.sign(sk, m);

    assertEquals(BlsVote.PUBLIC_KEY_SIZE, pk.length);
    assertEquals(BlsVote.SIGNATURE_SIZE, sig.length);
    assertTrue(BlsVote.verify(pk, m, sig));
  }

  @Test
  void verifyRejectsWrongMessage() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] sig = BlsVote.sign(sk, msg("slot=42|eb=abcd"));
    assertFalse(BlsVote.verify(pk, msg("slot=43|eb=abcd"), sig));
  }

  @Test
  void verifyRejectsWrongKey() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] otherPk = BlsVote.publicKey(BlsVote.secretKeyFromSeed(msg("pool-2")));
    byte[] m = msg("slot=42|eb=abcd");
    assertFalse(BlsVote.verify(otherPk, m, BlsVote.sign(sk, m)));
  }

  @Test
  void verifyRejectsMalformedSignatureWithoutThrowing() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    assertFalse(BlsVote.verify(pk, msg("m"), new byte[BlsVote.SIGNATURE_SIZE]));
    assertFalse(BlsVote.verify(pk, msg("m"), new byte[] {1, 2, 3}));
  }

  @Test
  void aggregateSignaturesOverSameMessageVerifyAsQuorum() {
    // The Leios committee scenario: many members BLS-sign the same slot||eb_hash message; their
    // signatures aggregate to one G1 point, their keys to one G2 point, and the pair verifies.
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.sign(sk, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    assertEquals(BlsVote.SIGNATURE_SIZE, aggSig.length);
    assertTrue(BlsVote.fastAggregateVerify(pks, m, aggSig));
  }

  @Test
  void aggregateVerifyFailsIfASignerIsMissingFromTheKeySet() {
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.sign(sk, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    // Drop one public key: the aggregate key no longer matches the aggregate signature.
    pks.remove(0);
    assertFalse(BlsVote.fastAggregateVerify(pks, m, aggSig));
  }

  @Test
  void aggregateVerifyFailsOnTamperedSignature() {
    byte[] m = msg("slot=100|eb=deadbeef");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("committee-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.sign(sk, m));
    }
    // Replace one signer's signature with a signature over a different message.
    sigs.set(0, BlsVote.sign(BlsVote.secretKeyFromSeed(msg("committee-0")), msg("other")));
    assertFalse(BlsVote.fastAggregateVerify(pks, m, BlsVote.aggregateSignatures(sigs)));
  }

  @Test
  void fastAggregateVerifyRejectsEmptyKeySet() {
    assertFalse(BlsVote.fastAggregateVerify(List.of(), msg("m"), new byte[BlsVote.SIGNATURE_SIZE]));
  }

  @Test
  void aggregateEmptyThrows() {
    assertThrows(IllegalArgumentException.class, () -> BlsVote.aggregateSignatures(List.of()));
    assertThrows(IllegalArgumentException.class, () -> BlsVote.aggregatePublicKeys(List.of()));
  }

  @Test
  void proofOfPossessionRoundTrips() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.proofOfPossession(sk, pk);
    assertTrue(BlsVote.verifyProofOfPossession(pk, pop));
  }

  @Test
  void proofOfPossessionRejectsWrongKey() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] otherPk = BlsVote.publicKey(BlsVote.secretKeyFromSeed(msg("pool-2")));
    assertFalse(BlsVote.verifyProofOfPossession(otherPk, BlsVote.proofOfPossession(sk, pk)));
  }

  @Test
  void domainSeparationKeepsVotesAndPopsDistinct() {
    // A plain vote signature over the public-key bytes must NOT validate as a proof of possession:
    // the two use distinct domain-separation tags.
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] voteOverPk = BlsVote.sign(sk, pk);
    assertFalse(BlsVote.verifyProofOfPossession(pk, voteOverPk));
  }

  // ---- subgroup / identity / rogue-point hardening (security review) ----------------------------
  //
  // Verification must reject points that are not in the prime-order subgroup, and the identity
  // (point at infinity). The on-curve-only pairing path would otherwise accept them — the off-
  // subgroup rejection is delegated to Bls12381.g1Uncompress/g2Uncompress (the P1_IN_G1/P2_IN_G2
  // check), which validG1/validG2 invoke; these tests cover the identity element (a concrete
  // forgery), rogue keys that sum to the identity, and malformed encodings.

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
        BlsVote.verify(g2Identity(), m, g1Identity()),
        "identity pk + identity sig must not verify");

    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] sig = BlsVote.sign(sk, m);
    assertFalse(BlsVote.verify(g2Identity(), m, sig), "identity pk must not verify a real sig");
    assertFalse(
        BlsVote.verify(pk, m, g1Identity()), "identity sig must not verify under a real key");
  }

  @Test
  void verifyProofOfPossessionRejectsIdentity() {
    assertFalse(BlsVote.verifyProofOfPossession(g2Identity(), g1Identity()));
  }

  @Test
  void verifyRejectsWrongLengthPublicKey() {
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] m = msg("m");
    byte[] sig = BlsVote.sign(sk, m);
    assertFalse(BlsVote.verify(new byte[BlsVote.PUBLIC_KEY_SIZE - 1], m, sig));
    assertFalse(BlsVote.verify(new byte[BlsVote.PUBLIC_KEY_SIZE + 1], m, sig));
  }

  @Test
  void aggregateRejectsAnIdentityComponent() {
    byte[] realSig = BlsVote.sign(BlsVote.secretKeyFromSeed(msg("c-0")), msg("m"));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.aggregateSignatures(List.of(realSig, g1Identity())));
    byte[] realPk = BlsVote.publicKey(BlsVote.secretKeyFromSeed(msg("c-0")));
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.aggregatePublicKeys(List.of(realPk, g2Identity())));
  }

  @Test
  void fastAggregateVerifyRejectsIdentityInTheKeySet() {
    byte[] m = msg("slot=1|eb=00");
    List<byte[]> pks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      BigInteger sk = BlsVote.secretKeyFromSeed(msg("c-" + i));
      pks.add(BlsVote.publicKey(sk));
      sigs.add(BlsVote.sign(sk, m));
    }
    byte[] aggSig = BlsVote.aggregateSignatures(sigs);
    pks.add(g2Identity()); // a rogue identity key smuggled into the committee key set
    assertFalse(BlsVote.fastAggregateVerify(pks, m, aggSig));
  }

  @Test
  void fastAggregateVerifyRejectsRogueKeysSummingToIdentity() {
    // pk and -pk are each a valid subgroup point, but their aggregate is the identity — which the
    // verify path must reject (an aggregate public key of the point at infinity).
    byte[] m = msg("m");
    BigInteger sk = BlsVote.secretKeyFromSeed(msg("pool-1"));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] negPk = Bls12381.g2Neg(pk);
    byte[] sig = BlsVote.sign(sk, m);
    assertFalse(BlsVote.fastAggregateVerify(List.of(pk, negPk), m, sig));
  }
}
