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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The <b>real Leios vote signature scheme</b> (CIP-0164 §5), pinned to the reference
 * ouroboros-leios {@code crypto-benchmarks.rs/src/bls_vote.rs}: DST {@code "Leios"}, the election
 * id as the hash-to-curve augmentation, a non-persistent vote = {@code (sigma_eid, sigma_m)}, a
 * persistent vote = {@code sigma_m} alone. The signature is byte-exact with the reference by
 * construction (same blst {@code hash_to_g1}; blst's {@code aug} is a literal message prefix).
 * These cover sign→verify, the eid/eb binding, and that the subgroup-check hardening holds on the
 * new verify path.
 */
final class BlsLeiosVoteTest {

  private static final BigInteger SK = BlsVote.secretKeyFromSeed("leios-voter-seed".getBytes());
  private static final byte[] PK = BlsVote.publicKey(SK);

  private static byte[] bytes(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  @Test
  void nonpersistentVoteVerifies() {
    byte[] eid = bytes(1, 8);
    byte[] eb = bytes(2, 32);
    byte[][] vote = BlsVote.genVote(SK, eid, eb); // {sigma_eid, sigma_m}
    assertEquals(2, vote.length);
    assertEquals(BlsVote.SIGNATURE_SIZE, vote[0].length, "sigma_eid is a 48-byte G1 point");
    assertEquals(BlsVote.SIGNATURE_SIZE, vote[1].length, "sigma_m is a 48-byte G1 point");
    assertTrue(BlsVote.verifyNonpersistentVote(PK, eid, eb, vote[0], vote[1]));
    // Each half is itself a valid prime-order G1 point (the structural check the live relay
    // applies).
    Bls12381.g1Uncompress(vote[0]);
    Bls12381.g1Uncompress(vote[1]);
  }

  @Test
  void persistentVoteVerifies() {
    byte[] eid = bytes(3, 8);
    byte[] eb = bytes(4, 32);
    byte[] sigmaM = BlsVote.signVoteMessage(SK, eid, eb);
    assertTrue(BlsVote.verifyPersistentVote(PK, eid, eb, sigmaM));
  }

  @Test
  void voteBindsToTheElectionId() {
    byte[] eid = bytes(5, 8);
    byte[] eb = bytes(6, 32);
    byte[] sigmaM = BlsVote.signVoteMessage(SK, eid, eb);
    assertTrue(BlsVote.verifyPersistentVote(PK, eid, eb, sigmaM));
    // The same signature must NOT verify under a different election id (eid is the augmentation).
    assertFalse(BlsVote.verifyPersistentVote(PK, bytes(99, 8), eb, sigmaM));
  }

  @Test
  void voteBindsToTheEbHash() {
    byte[] eid = bytes(7, 8);
    byte[] sigmaM = BlsVote.signVoteMessage(SK, eid, bytes(8, 32));
    assertFalse(
        BlsVote.verifyPersistentVote(PK, eid, bytes(9, 32), sigmaM),
        "a vote must not verify against a different EB hash");
  }

  @Test
  void eligibilitySignatureIsOverTheEmptyMessage() {
    byte[] eid = bytes(10, 8);
    byte[] sigmaEid = BlsVote.signEligibility(SK, eid);
    // sigma_eid = sign(sk, eid, "") — verifies as a Leios signature over (eid, empty message).
    assertTrue(BlsVote.verifyLeios(PK, eid, new byte[0], sigmaEid));
    // It is distinct from sigma_m over a non-empty EB (different message).
    byte[] sigmaM = BlsVote.signVoteMessage(SK, eid, bytes(11, 32));
    assertFalse(Arrays.equals(sigmaEid, sigmaM));
  }

  @Test
  void signingIsDeterministic() {
    byte[] eid = bytes(12, 8);
    byte[] eb = bytes(13, 32);
    assertEquals(
        java.util.HexFormat.of().formatHex(BlsVote.signVoteMessage(SK, eid, eb)),
        java.util.HexFormat.of().formatHex(BlsVote.signVoteMessage(SK, eid, eb)));
  }

  @Test
  void verifyRejectsWrongKeyAndMalformedPoints() {
    byte[] eid = bytes(14, 8);
    byte[] eb = bytes(15, 32);
    byte[] sigmaM = BlsVote.signVoteMessage(SK, eid, eb);
    // A different committee member's key must not verify our vote.
    byte[] otherPk = BlsVote.publicKey(BlsVote.secretKeyFromSeed("another-voter".getBytes()));
    assertFalse(BlsVote.verifyPersistentVote(otherPk, eid, eb, sigmaM));
    // Subgroup-check hardening on the new path: the identity G1 (infinity flag) is rejected, as is
    // a
    // wrong-length signature — verify returns false, never throws.
    byte[] identityG1 = new byte[48];
    identityG1[0] = (byte) 0xC0; // compressed + infinity flags
    assertFalse(BlsVote.verifyPersistentVote(PK, eid, eb, identityG1));
    assertFalse(BlsVote.verifyPersistentVote(PK, eid, eb, new byte[47]));
  }
}
