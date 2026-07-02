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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * B3.5 offline gate (lode/plan/leios-block-adoption-milestone.md) — the <b>producer-side</b> Leios
 * certification round trip bound to a real Endorser Block: an {@link EndorserBlock} is forged, every
 * committee member casts a vote over the EB's own {@link EndorserBlock#id()} via {@link
 * LeiosVoter#vote}, the producer collects a quorum with {@link EbCertifier}, and the resulting
 * {@link LeiosCertificate} verifies under {@link EbCertVerifier}.
 *
 * <p>This complements the existing coverage rather than duplicating it: {@code EbCertVerifierTest}
 * aggregates {@code sigma_m} by hand and {@code FaEbCertifierTest} exercises the mixed
 * persistent+non-persistent path — neither drives the persistent producer path ({@code
 * LeiosVoter.vote → EbCertifier.addVote → certificate()}) end-to-end bound to {@code
 * EndorserBlock.id()}, which is the exact acceptance predicate the milestone names. Purely offline
 * (real blst via FFM, no network / node / snapshot), so CI-able.
 */
final class LeiosEbCertProducerGateTest {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4; // quorum τ = 0.75 of committee stake

  /** A committee member with a deterministic BLS key and a known stake. */
  private record Voter(byte[] poolId, BigInteger sk, byte[] pk, long stake) {}

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static byte[] eid(int seed) {
    return new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) seed};
  }

  /** Five pools with stakes 100,80,60,40,20 (total 300); keys derived from each pool id. */
  private static List<Voter> voters() {
    List<Voter> vs = new ArrayList<>();
    long[] stakes = {100, 80, 60, 40, 20};
    for (int i = 0; i < stakes.length; i++) {
      byte[] poolId = pid(i + 1);
      BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
      vs.add(new Voter(poolId, sk, BlsVote.publicKey(sk), stakes[i]));
    }
    return vs;
  }

  private static LeiosCommittee committeeOf(List<Voter> vs) {
    List<PoolStake> dist = new ArrayList<>();
    for (Voter v : vs) {
      dist.add(new PoolStake(v.poolId(), v.stake()));
    }
    return LeiosCommittee.select(dist, 1, 1); // σ_c = 1 ⇒ full persistent committee
  }

  /** Public keys indexed by committee voter_id (i.e. in {@code members()} order). */
  private static List<byte[]> keysInVoterOrder(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.secretKeyFromSeed(m.poolId())));
    }
    return keys;
  }

  private static EndorserBlock sampleEb() {
    byte[] tx1 = new byte[32];
    tx1[0] = (byte) 0xAA;
    byte[] tx2 = new byte[32];
    tx2[0] = (byte) 0xBB;
    return new EndorserBlock(
        List.of(new EndorserBlock.TxRef(tx1, 1200), new EndorserBlock.TxRef(tx2, 800)));
  }

  @Test
  void producerGathersAQuorumBoundToTheEbAndTheCertificateVerifies() {
    List<Voter> vs = voters();
    LeiosCommittee c = committeeOf(vs);
    List<byte[]> keys = keysInVoterOrder(c);
    byte[] electionId = eid(42);

    EndorserBlock eb = sampleEb();
    byte[] ebHash = eb.id(); // votes bind to the EB's own hash, not an arbitrary blob

    EbCertifier certifier = new EbCertifier(c, keys, electionId, ebHash, TAU_NUM, TAU_DEN);
    for (LeiosCommittee.Member m : c.members()) {
      BigInteger sk = BlsVote.secretKeyFromSeed(m.poolId());
      LeiosVote vote = LeiosVoter.vote(c, m.poolId(), sk, electionId, ebHash).orElseThrow();
      certifier.addVote(vote);
      if (certifier.hasQuorum()) {
        break; // a producer stops collecting once a quorum of stake has signed
      }
    }

    assertTrue(certifier.hasQuorum(), "top-stake members {100,80,60}=240 ≥ 0.75·300=225");
    LeiosCertificate cert = certifier.certificate().orElseThrow();
    assertArrayEquals(ebHash, cert.ebHash(), "the certificate anchors this EB");

    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, keys, cert, ebHash, electionId, TAU_NUM, TAU_DEN);
    assertTrue(r.valid(), r::reason);
  }

  @Test
  void aSubQuorumOfStakeProducesNoCertificate() {
    List<Voter> vs = voters();
    LeiosCommittee c = committeeOf(vs);
    List<byte[]> keys = keysInVoterOrder(c);
    byte[] electionId = eid(7);
    byte[] ebHash = sampleEb().id();

    EbCertifier certifier = new EbCertifier(c, keys, electionId, ebHash, TAU_NUM, TAU_DEN);
    // Only the two smallest members vote: 40 + 20 = 60 < 225.
    for (LeiosCommittee.Member m : c.members()) {
      if (m.stake() > 40) {
        continue;
      }
      BigInteger sk = BlsVote.secretKeyFromSeed(m.poolId());
      certifier.addVote(LeiosVoter.vote(c, m.poolId(), sk, electionId, ebHash).orElseThrow());
    }
    assertFalse(certifier.hasQuorum(), "60/300 is below the 0.75 quorum");
    assertTrue(certifier.certificate().isEmpty(), "no certificate below quorum");
  }

  @Test
  void aTamperedVoteIsRejectedByTheCertifier() {
    List<Voter> vs = voters();
    LeiosCommittee c = committeeOf(vs);
    List<byte[]> keys = keysInVoterOrder(c);
    byte[] electionId = eid(9);
    byte[] ebHash = sampleEb().id();

    LeiosCommittee.Member top = c.members().get(0);
    BigInteger sk = BlsVote.secretKeyFromSeed(top.poolId());
    LeiosVote.Persistent good =
        (LeiosVote.Persistent) LeiosVoter.vote(c, top.poolId(), sk, electionId, ebHash).orElseThrow();

    byte[] badSig = good.voteSignature().clone();
    badSig[10] ^= 0x01; // corrupt the BLS signature (kept 48 bytes so it decodes)
    LeiosVote.Persistent tampered =
        new LeiosVote.Persistent(electionId, good.persistentVoterId(), ebHash, badSig);

    EbCertifier certifier = new EbCertifier(c, keys, electionId, ebHash, TAU_NUM, TAU_DEN);
    assertFalse(certifier.addVote(tampered), "a vote with a bad signature must be rejected");
    // the genuine vote is still accepted afterwards
    assertTrue(certifier.addVote(good));
  }
}
