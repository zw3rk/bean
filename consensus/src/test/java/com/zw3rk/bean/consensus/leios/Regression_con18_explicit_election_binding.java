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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CON-18: the composite verifier's arity-5 path used to pass the certificate's <em>own</em> {@code
 * election_id} as the expected value into {@code EbCertVerifier} — making its check 1 ({@code
 * Arrays.equals(certificate.electionId(), electionId)}) a tautology. The expected election id is
 * now an explicit caller parameter: a caller that independently knows the election passes it (and a
 * mismatch is rejected); a caller without an election schedule passes {@code null} for
 * internal-consistency mode. These tests pin the explicit-binding arm on both the
 * persistent-committee and the mixed Fait-Accompli paths.
 */
final class Regression_con18_explicit_election_binding {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  private static byte[] bytes(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 29 + i);
    }
    return b;
  }

  /** stakes 100, 200, 300 (total 600) — seats: 0→100, 1→200, 2→300. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] createCip164Cert(
      LeiosCommittee c, List<Integer> signers, byte[] eid, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signVoteMessage(sk, eid, parentHash));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    return new LeiosCertificate(eid, parentHash, signers, List.of(), agg).encode();
  }

  @Test
  @DisplayName("CON-18: arity-5 cert verifies under its own election, rejects another")
  void explicitElectionBindingOnPersistentPath() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = bytes(20, 32);
    byte[] eid = bytes(1, 8);
    byte[] otherEid = bytes(2, 8);
    // Seats {1, 2} = 200 + 300 = 500 >= 3/4 * 600 = 450
    byte[] cert = createCip164Cert(c, List.of(1, 2), eid, parentHash);

    assertTrue(
        LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN, eid),
        "a quorum cert verifies under the election its signers signed");
    assertFalse(
        LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN, otherEid),
        "the same bytes must NOT verify as a different election (pre-fix: vacuous check passed)");

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertTrue(verifier.verify(cert, parentHash, eid));
    assertFalse(verifier.verify(cert, parentHash, otherEid));
  }

  @Test
  @DisplayName("CON-18: legacy overload keeps internal-consistency behaviour")
  void legacyOverloadUnchanged() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = bytes(21, 32);
    byte[] cert = createCip164Cert(c, List.of(1, 2), bytes(3, 8), parentHash);

    // The no-eid overload (follow path without an election schedule): unchanged verdicts.
    assertTrue(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
    assertFalse(
        LeiosCertVerifier.verify(cert, bytes(22, 32), c, k, TAU_NUM, TAU_DEN),
        "the independent parent-hash binding still applies");
  }

  @Test
  @DisplayName("CON-18: Fa path binds the expected election id too")
  void explicitElectionBindingOnFaPath() {
    // Whale + mediums with voters=3: the whale lands on a deterministic persistent seat (the same
    // shape FaEbCertifierTest relies on), so a persistent-only cert reaches quorum alone.
    byte[] whalePool = pid(0xCE);
    BigInteger whaleSk = BlsVote.secretKeyFromSeed("whale-con18".getBytes());
    List<LeiosRegistry.Entry> entries = new ArrayList<>();
    entries.add(new LeiosRegistry.Entry(whalePool, BlsVote.publicKey(whaleSk), 1000));
    List<BigInteger> mediumSk = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      mediumSk.add(BlsVote.secretKeyFromSeed(("medium-con18-" + i).getBytes()));
      entries.add(
          new LeiosRegistry.Entry(pid(0x10 + i), BlsVote.publicKey(mediumSk.get(i)), 200));
    }
    LeiosRegistry registry = LeiosRegistry.make(entries, 3);
    int whaleId = registry.persistentVoterId(whalePool).orElseThrow();

    byte[] eb = bytes(7, 32);
    byte[] eid = bytes(9, 8);
    byte[] otherEid = bytes(10, 8);
    FaEbCertifier certifier = new FaEbCertifier(registry, eid, eb, 1, 2);
    assertTrue(
        certifier.addVote(
            new LeiosVote.Persistent(eid, whaleId, eb, BlsVote.signVoteMessage(whaleSk, eid, eb))));
    assertTrue(certifier.hasQuorum(), "the whale alone is 1000/1000 >= 1/2");
    Optional<LeiosCertificate> cert = certifier.certificate();
    assertTrue(cert.isPresent());
    byte[] certBytes = cert.get().encode();

    assertTrue(
        LeiosCertVerifier.verifyFa(certBytes, eb, registry, 1, 2, eid),
        "a quorum cert verifies under the election its signers signed");
    assertFalse(
        LeiosCertVerifier.verifyFa(certBytes, eb, registry, 1, 2, otherEid),
        "the same bytes must NOT verify as a different election (pre-fix: vacuous check passed)");
  }
}
