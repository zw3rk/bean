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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests for {@link EbCertVerifier} against the CIP-0164 {@link LeiosCertificate}: build
 * a committee, derive a registered BLS key per member, have a quorum sign the bound {@code
 * (election_id, eb_hash)}, aggregate {@code sigma_m} into a certificate, and verify — plus the
 * adversarial negatives (below quorum, non-member signer, tampered signature, wrong EB hash, wrong
 * election id, key-set mismatch, empty signer set). Uses real blst (native).
 */
final class EbCertVerifierTest {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static byte[] eid(int seed) {
    return new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) seed};
  }

  /** A committee of 5 pools (stakes 100,80,60,40,20; total 300) with full coverage. */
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

  /** Secret keys aligned to voter_id, derived deterministically from each member's pool id. */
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

  /** Build a certificate: persistent signers each sign sigma_m over (eid,ebHash); aggregate. */
  private static LeiosCertificate certify(
      LeiosCommittee c, List<BigInteger> sks, List<Integer> signers, byte[] eid, byte[] ebHash) {
    List<byte[]> sigmaMs = new ArrayList<>();
    for (int id : signers) {
      sigmaMs.add(BlsVote.signVoteMessage(sks.get(id), eid, ebHash));
    }
    byte[] aggregate = BlsVote.aggregateSignatures(sigmaMs);
    return new LeiosCertificate(eid, ebHash, signers, List.of(), aggregate);
  }

  @Test
  void validQuorumCertificateVerifies() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(42);
    byte[] ebHash = new byte[32];
    // signers {0,1,2} = 240 ≥ 0.75·300 = 225.
    LeiosCertificate cert = certify(c, sks, List.of(2, 3, 4), eid, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertTrue(r.valid(), r.reason());
  }

  @Test
  void hc65AKeylessSeatsStakeNeverPadsTheQuorum() {
    // HC65: seats {3,4} = 180 < 225; the keyless seat 2 (60) would pad them to 240 ≥ 225. Upstream
    // refuses a keyless bit before any weight (SignerWithoutKey, cardano-crypto-leios Leios.hs).
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(7);
    byte[] ebHash = new byte[32];
    List<byte[]> keys = publicKeys(sks);
    keys.set(2, LeiosVoteTally.keylessSeatKey());
    LeiosCertificate keyedOnly = certify(c, sks, List.of(3, 4), eid, ebHash);
    LeiosCertificate padded =
        new LeiosCertificate(
            eid, ebHash, List.of(2, 3, 4), List.of(), keyedOnly.aggregatedVoteSig());
    EbCertVerifier.Result r = EbCertVerifier.verify(c, keys, padded, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertEquals("certificate names a keyless signer", r.reason());
    // Positive control: keyed seats that reach τ on their own still verify beside a keyless seat.
    keys.set(0, LeiosVoteTally.keylessSeatKey()); // seat 0 (20) keyless, unsigned
    LeiosCertificate keyedQuorum = certify(c, sks, List.of(2, 3, 4), eid, ebHash);
    keys.set(2, publicKeys(sks).get(2));
    EbCertVerifier.Result ok =
        EbCertVerifier.verify(c, keys, keyedQuorum, ebHash, eid, TAU_NUM, TAU_DEN);
    assertTrue(ok.valid(), ok.reason());
  }

  @Test
  void belowQuorumRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(1);
    byte[] ebHash = new byte[32];
    // signers {3,4} = 80+100 = 180 < 225 (respin ascending seats).
    LeiosCertificate cert = certify(c, sks, List.of(3, 4), eid, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("below quorum"), r.reason());
  }

  @Test
  void tamperedAggregateSignatureRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(7);
    byte[] ebHash = new byte[32];
    LeiosCertificate good = certify(c, sks, List.of(2, 3, 4), eid, ebHash);
    byte[] sig = good.aggregatedVoteSig();
    sig[0] ^= 0x01; // flip a bit
    LeiosCertificate tampered = new LeiosCertificate(eid, ebHash, List.of(2, 3, 4), List.of(), sig);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), tampered, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("signature"), r.reason());
  }

  @Test
  void wrongEbHashRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(9);
    byte[] ebHash = new byte[32];
    LeiosCertificate cert = certify(c, sks, List.of(2, 3, 4), eid, ebHash);
    byte[] otherHash = new byte[32];
    otherHash[31] = 1;
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, otherHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
  }

  @Test
  void wrongElectionIdRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] ebHash = new byte[32];
    LeiosCertificate cert = certify(c, sks, List.of(2, 3, 4), eid(9), ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid(10), TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("election_id"), r.reason());
  }

  @Test
  void nonMemberSignerRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(1);
    byte[] ebHash = new byte[32];
    // Name index 5 (= committee size, out of range) as a persistent signer.
    LeiosCertificate cert =
        new LeiosCertificate(eid, ebHash, List.of(5), List.of(), new byte[BlsVote.SIGNATURE_SIZE]);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("non-member"), r.reason());
  }

  @Test
  void keySetSizeMismatchRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(1);
    byte[] ebHash = new byte[32];
    LeiosCertificate cert = certify(c, sks, List.of(2, 3, 4), eid, ebHash);
    List<byte[]> tooFewKeys = publicKeys(sks).subList(0, 3);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, tooFewKeys, cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("size"), r.reason());
  }

  @Test
  void emptySignerSetRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(1);
    byte[] ebHash = new byte[32];
    LeiosCertificate cert =
        new LeiosCertificate(eid, ebHash, List.of(), List.of(), new byte[BlsVote.SIGNATURE_SIZE]);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertEquals("certificate names no signers", r.reason());
  }
}
