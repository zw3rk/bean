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
}
