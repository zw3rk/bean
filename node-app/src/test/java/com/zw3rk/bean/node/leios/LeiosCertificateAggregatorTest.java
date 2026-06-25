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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoter;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2.5 — {@link LeiosCertificateAggregator}: feed received committee votes to the {@link
 * com.zw3rk.bean.consensus.leios.EbCertifier} and finalize a {@link LeiosCertificate} once a
 * quorum of stake has signed. Below quorum → no certificate; the finalized cert verifies under
 * {@link EbCertVerifier}.
 */
final class LeiosCertificateAggregatorTest {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  /** Three equal-stake pools; τ = 3/4 ⇒ quorum needs ≥ 3 of the 3 (committee covers all stake). */
  private record Setup(
      LeiosCommittee committee, List<byte[]> keys, List<BigInteger> sks, byte[] eb, byte[] eid) {}

  private static Setup setup() {
    List<PoolStake> dist = new ArrayList<>();
    List<BigInteger> sks = new ArrayList<>();
    List<byte[]> keys = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      dist.add(new PoolStake(pid(i), 100));
    }
    LeiosCommittee committee = LeiosCommittee.select(dist, 1, 1);
    // keys indexed by voter_id (descending-stake order; equal stake → pool-id ascending).
    for (LeiosCommittee.Member m : committee.members()) {
      BigInteger sk = BlsVote.secretKeyFromSeed(m.poolId());
      sks.add(sk);
      keys.add(BlsVote.publicKey(sk));
    }
    return new Setup(committee, keys, sks, new byte[32], new byte[8]);
  }

  private static LeiosVote voteOf(Setup s, int voterId) {
    byte[] poolId = s.committee().member(voterId).orElseThrow().poolId();
    return LeiosVoter.vote(s.committee(), poolId, s.sks().get(voterId), s.eid(), s.eb())
        .orElseThrow();
  }

  @Test
  void quorumReachedYieldsAVerifiableCertificate() {
    Setup s = setup();
    LeiosCertificateAggregator agg =
        LeiosCertificateAggregator.forCommittee(s.committee(), s.keys(), s.eid(), s.eb(), 3, 4);

    assertTrue(agg.offer(voteOf(s, 0)));
    assertTrue(agg.offer(voteOf(s, 1)));
    assertFalse(agg.hasQuorum(), "2 of 3 stake < 3/4");
    assertTrue(agg.certificate().isEmpty());

    assertTrue(agg.offer(voteOf(s, 2)));
    assertTrue(agg.hasQuorum(), "3 of 3 stake ≥ 3/4");
    Optional<LeiosCertificate> cert = agg.certificate();
    assertTrue(cert.isPresent());
    EbCertVerifier.Result r =
        EbCertVerifier.verify(s.committee(), s.keys(), cert.get(), s.eb(), s.eid(), 3, 4);
    assertTrue(r.valid(), "finalized cert verifies: " + r.reason());
  }

  @Test
  void belowQuorumYieldsNoCertificate() {
    Setup s = setup();
    LeiosCertificateAggregator agg =
        LeiosCertificateAggregator.forCommittee(s.committee(), s.keys(), s.eid(), s.eb(), 3, 4);
    agg.offer(voteOf(s, 0));
    assertFalse(agg.hasQuorum());
    assertTrue(agg.certificate().isEmpty(), "1 of 3 stake is below quorum");
  }

  @Test
  void rejectsAWrongTargetVote() {
    Setup s = setup();
    LeiosCertificateAggregator agg =
        LeiosCertificateAggregator.forCommittee(s.committee(), s.keys(), s.eid(), s.eb(), 3, 4);
    byte[] otherEb = new byte[32];
    otherEb[0] = 9;
    LeiosVote wrong =
        LeiosVoter.vote(
                s.committee(),
                s.committee().member(0).orElseThrow().poolId(),
                s.sks().get(0),
                s.eid(),
                otherEb)
            .orElseThrow();
    assertFalse(agg.offer(wrong), "a vote for a different EB is rejected");
  }
}
