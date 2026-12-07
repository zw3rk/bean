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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link EbCertifier}: collecting committee votes until quorum, the certificate it then
 * produces (which {@link EbCertVerifier} accepts), and the rejection of votes that target the wrong
 * EB/slot, name a non-member, repeat a voter, or carry a bad signature. Real blst.
 */
final class EbCertifierTest {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;
  private static final byte[] EID = {1, 2, 3, 4, 5, 6, 7, 8};

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(
            new PoolStake(pid(1), 100),
            new PoolStake(pid(2), 80),
            new PoolStake(pid(3), 60),
            new PoolStake(pid(4), 40),
            new PoolStake(pid(5), 20)),
        1,
        1);
  }

  private static List<BigInteger> secretKeys(LeiosCommittee c) {
    List<BigInteger> sks = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      sks.add(BlsVote.secretKeyFromSeed(m.poolId()));
    }
    return sks;
  }

  private static List<byte[]> publicKeys(List<BigInteger> sks) {
    List<byte[]> pks = new ArrayList<>();
    for (BigInteger sk : sks) {
      pks.add(BlsVote.publicKey(sk));
    }
    return pks;
  }

  @Test
  void aggregatesToAVerifiableCertificateOnceQuorumReached() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    List<byte[]> pks = publicKeys(sks);
    byte[] ebHash = new byte[32];
    EbCertifier certifier = new EbCertifier(c, pks, EID, ebHash, TAU_NUM, TAU_DEN);

    // Respin seat order is stake-ASCENDING: seats {0..4} carry stakes {20,40,60,80,100}.
    // voters 4 (100) + 3 (80) = 180 < 225 → not yet a quorum.
    assertTrue(certifier.addVote(vote(c, sks, 4, ebHash)));
    assertTrue(certifier.addVote(vote(c, sks, 3, ebHash)));
    assertFalse(certifier.hasQuorum());
    assertTrue(certifier.certificate().isEmpty());

    // voter 2 (60) → 240 ≥ 225 → quorum.
    assertTrue(certifier.addVote(vote(c, sks, 2, ebHash)));
    assertTrue(certifier.hasQuorum());
    Optional<LeiosCertificate> cert = certifier.certificate();
    assertTrue(cert.isPresent());
    assertTrue(EbCertVerifier.verify(c, pks, cert.get(), ebHash, EID, TAU_NUM, TAU_DEN).valid());
  }

  @Test
  void rejectsVotesForTheWrongTarget() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] ebHash = new byte[32];
    EbCertifier certifier = new EbCertifier(c, publicKeys(sks), EID, ebHash, TAU_NUM, TAU_DEN);

    // Wrong election id.
    byte[] otherEid = {9, 9, 9, 9, 9, 9, 9, 9};
    byte[] sig = BlsVote.signVoteMessage(sks.get(0), otherEid, ebHash);
    assertFalse(certifier.addVote(new LeiosVote.Persistent(otherEid, 0, ebHash, sig)));
    // Wrong EB hash.
    byte[] other = new byte[32];
    other[0] = 9;
    assertFalse(
        certifier.addVote(
            new LeiosVote.Persistent(
                EID, 0, other, BlsVote.signVoteMessage(sks.get(0), EID, other))));
  }

  @Test
  void rejectsNonMemberDuplicateAndBadSignature() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] ebHash = new byte[32];
    EbCertifier certifier = new EbCertifier(c, publicKeys(sks), EID, ebHash, TAU_NUM, TAU_DEN);

    // Non-member voter id.
    assertFalse(
        certifier.addVote(
            new LeiosVote.Persistent(
                EID, 9, ebHash, BlsVote.signVoteMessage(sks.get(0), EID, ebHash))));
    // Bad signature for a real member.
    assertFalse(
        certifier.addVote(
            new LeiosVote.Persistent(EID, 0, ebHash, new byte[BlsVote.SIGNATURE_SIZE])));
    // First valid vote accepted; a second from the same voter rejected (equivocation/dup).
    assertTrue(certifier.addVote(vote(c, sks, 0, ebHash)));
    assertFalse(certifier.addVote(vote(c, sks, 0, ebHash)));
  }

  /**
   * AD150: the certifier keeps its own copy of a voter's sigma_m, so mutating the vote's live
   * signature array after addVote cannot corrupt the later aggregate. (+) the same flow without a
   * mutation certifies; (-) with the mutation the certificate still verifies.
   */
  @Test
  void ad150_mutatingTheVoteAfterAddVoteDoesNotCorruptTheAggregate() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    List<byte[]> pks = publicKeys(sks);
    byte[] ebHash = new byte[32];
    EbCertifier certifier = new EbCertifier(c, pks, EID, ebHash, TAU_NUM, TAU_DEN);
    List<LeiosVote.Persistent> votes = new ArrayList<>();
    for (int id : new int[] {4, 3, 2}) {
      LeiosVote.Persistent p = (LeiosVote.Persistent) vote(c, sks, id, ebHash);
      votes.add(p);
      assertTrue(certifier.addVote(p));
    }
    for (LeiosVote.Persistent p : votes) {
      p.voteSignature()[0] ^= (byte) 0xFF; // a post-offer write through the live accessor array
    }
    Optional<LeiosCertificate> cert = certifier.certificate();
    assertTrue(cert.isPresent());
    assertTrue(EbCertVerifier.verify(c, pks, cert.get(), ebHash, EID, TAU_NUM, TAU_DEN).valid());
  }

  private static LeiosVote vote(
      LeiosCommittee c, List<BigInteger> sks, int voterId, byte[] ebHash) {
    return LeiosVoter.vote(
            c, c.member(voterId).orElseThrow().poolId(), sks.get(voterId), EID, ebHash)
        .orElseThrow();
  }
}
