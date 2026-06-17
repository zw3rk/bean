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
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * End-to-end tests for {@link EbCertVerifier}: build a committee, derive a registered BLS key per
 * member, have a quorum sign the bound message, aggregate into a certificate, and verify — plus the
 * adversarial negatives (below quorum, non-member signer, tampered signature, wrong EB hash,
 * key-set mismatch). Uses real blst (native).
 */
final class EbCertVerifierTest {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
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

  /** Build a certificate: the given signers each sign slot‖ebHash; aggregate into the cert. */
  private static LeiosCertificate certify(
      LeiosCommittee c, List<BigInteger> sks, List<Integer> signers, long slot, byte[] ebHash) {
    byte[] msg = LeiosVote.signingMessage(slot, ebHash);
    List<byte[]> sigs = new ArrayList<>();
    for (int id : signers) {
      sigs.add(BlsVote.sign(sks.get(id), msg));
    }
    return LeiosCertificate.fromSigners(signers, c.size(), BlsVote.aggregateSignatures(sigs));
  }

  @Test
  void validQuorumCertificateVerifies() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    long slot = 4242;
    byte[] ebHash = new byte[32];
    // signers {0,1,2} = 240 ≥ 0.75·300 = 225.
    LeiosCertificate cert = certify(c, sks, List.of(0, 1, 2), slot, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, slot, TAU_NUM, TAU_DEN);
    assertTrue(r.valid(), r.reason());
  }

  @Test
  void belowQuorumRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    long slot = 1;
    byte[] ebHash = new byte[32];
    // signers {0,1} = 180 < 225.
    LeiosCertificate cert = certify(c, sks, List.of(0, 1), slot, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, slot, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("below quorum"), r.reason());
  }

  @Test
  void tamperedAggregateSignatureRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    long slot = 7;
    byte[] ebHash = new byte[32];
    LeiosCertificate good = certify(c, sks, List.of(0, 1, 2), slot, ebHash);
    byte[] sig = good.aggregateSignature();
    sig[0] ^= 0x01; // flip a bit
    LeiosCertificate tampered = LeiosCertificate.fromSigners(List.of(0, 1, 2), c.size(), sig);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), tampered, ebHash, slot, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("signature"), r.reason());
  }

  @Test
  void wrongEbHashRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    long slot = 9;
    byte[] ebHash = new byte[32];
    LeiosCertificate cert = certify(c, sks, List.of(0, 1, 2), slot, ebHash);
    byte[] otherHash = new byte[32];
    otherHash[31] = 1;
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, otherHash, slot, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
  }

  @Test
  void nonMemberSignerRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    // Hand-craft a bitfield naming index 5 (= committee size, out of range), bypassing fromSigners.
    byte[] bitfield = new byte[(c.size() + 7) >>> 3];
    bitfield[5 >>> 3] |= (byte) (1 << (5 & 7));
    LeiosCertificate cert = new LeiosCertificate(bitfield, new byte[BlsVote.SIGNATURE_SIZE]);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, new byte[32], 1, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("non-member"), r.reason());
  }

  @Test
  void keySetSizeMismatchRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    LeiosCertificate cert = certify(c, sks, List.of(0, 1, 2), 1, new byte[32]);
    List<byte[]> tooFewKeys = publicKeys(sks).subList(0, 3);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, tooFewKeys, cert, new byte[32], 1, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("size"), r.reason());
  }

  @Test
  void emptySignerSetRejected() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    LeiosCertificate cert =
        new LeiosCertificate(new byte[(c.size() + 7) >>> 3], new byte[BlsVote.SIGNATURE_SIZE]);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, new byte[32], 1, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertEquals("certificate names no signers", r.reason());
  }
}
