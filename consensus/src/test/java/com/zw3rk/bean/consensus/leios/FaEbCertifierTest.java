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
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The producer side of the mixed Fait-Accompli flow ({@link FaEbCertifier}): collect persistent +
 * non-persistent votes over a {@link LeiosRegistry} and aggregate them into a {@link
 * LeiosCertificate} that {@link EbCertVerifier#verifyFa} accepts (the {@code gen_cert} → {@code
 * verify_cert} round trip).
 */
final class FaEbCertifierTest {

  private static final int VOTERS = 3;
  private static final int MEDIUMS = 4;
  private static final int WHALE_TAG = 0xCE;
  private static final byte[] EB = ebHash(7);

  private static LeiosRegistry registry;
  private static BigInteger whaleSk;
  private static BigInteger[] mediumSk;
  private static byte[][] mediumPool;

  @BeforeAll
  static void setup() {
    whaleSk = BlsVote.secretKeyFromSeed("whale".getBytes());
    List<LeiosRegistry.Entry> entries = new ArrayList<>();
    entries.add(new LeiosRegistry.Entry(pool(WHALE_TAG), BlsVote.publicKey(whaleSk), 1000));
    mediumSk = new BigInteger[MEDIUMS];
    mediumPool = new byte[MEDIUMS][];
    for (int i = 0; i < MEDIUMS; i++) {
      mediumSk[i] = BlsVote.secretKeyFromSeed(("medium-" + i).getBytes());
      mediumPool[i] = pool(0x10 + i);
      entries.add(new LeiosRegistry.Entry(mediumPool[i], BlsVote.publicKey(mediumSk[i]), 200));
    }
    registry = LeiosRegistry.make(entries, VOTERS);
  }

  @Test
  void collectsAMixedQuorumAndProducesACertVerifyFaAccepts() {
    Found f = findEligibleEid();
    FaEbCertifier certifier = new FaEbCertifier(registry, f.eid(), EB, 1, 2);

    // whale (persistent id 0) + one eligible medium ⇒ stake 1000 + 200 = 1200 of 1800 ≥ 1/2.
    assertTrue(certifier.addVote(whalePersistentVote(f.eid())));
    assertTrue(certifier.addVote(nonPersistentVote(f.medium(), f.eid())));
    assertEquals(2, certifier.collectedCount());
    assertTrue(certifier.hasQuorum());

    Optional<LeiosCertificate> cert = certifier.certificate();
    assertTrue(cert.isPresent());
    assertTrue(cert.get().nonpersistentVoters().size() >= 1, "carries a non-persistent signer");
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert.get(), EB, f.eid(), 1, 2);
    assertTrue(r.valid(), () -> "self-produced cert must verify: " + r.reason());
  }

  @Test
  void noCertificateUntilQuorumIsReached() {
    Found f = findEligibleEid();
    // Demand a quorum the whale alone (1000/1800) cannot meet, but whale + a medium (1200) can.
    FaEbCertifier certifier = new FaEbCertifier(registry, f.eid(), EB, 3, 5); // 60%
    assertTrue(certifier.addVote(whalePersistentVote(f.eid())));
    assertFalse(certifier.hasQuorum(), "whale alone is 1000/1800 < 3/5");
    assertTrue(certifier.certificate().isEmpty());
    assertTrue(certifier.addVote(nonPersistentVote(f.medium(), f.eid())));
    assertTrue(certifier.hasQuorum(), "1200/1800 = 2/3 ≥ 3/5");
    assertTrue(certifier.certificate().isPresent());
  }

  @Test
  void rejectsWrongTargetEquivocationAndIneligible() {
    Found f = findEligibleEid();
    FaEbCertifier certifier = new FaEbCertifier(registry, f.eid(), EB, 1, 2);

    // wrong election id
    assertFalse(certifier.addVote(whalePersistentVote(eid(200))));
    // a non-member persistent id
    assertFalse(
        certifier.addVote(
            new LeiosVote.Persistent(
                f.eid(), 9, EB, BlsVote.signVoteMessage(whaleSk, f.eid(), EB))));
    // valid whale, then equivocation (second whale vote rejected)
    assertTrue(certifier.addVote(whalePersistentVote(f.eid())));
    assertFalse(certifier.addVote(whalePersistentVote(f.eid())));

    // an ineligible non-persistent signer is rejected
    Found ineligible = findIneligibleEid();
    FaEbCertifier c2 = new FaEbCertifier(registry, ineligible.eid(), EB, 1, 2);
    assertFalse(c2.addVote(nonPersistentVote(ineligible.medium(), ineligible.eid())));
  }

  // ---- helpers --------------------------------------------------------------

  private record Found(byte[] eid, int medium) {}

  private static Found findEligibleEid() {
    return search(true);
  }

  private static Found findIneligibleEid() {
    return search(false);
  }

  private static Found search(boolean wantEligible) {
    for (int e = 0; e < 256; e++) {
      byte[] eid = eid(e);
      for (int i = 0; i < MEDIUMS; i++) {
        byte[] sigmaEid = BlsVote.signEligibility(mediumSk[i], eid);
        boolean ok =
            LeiosSortition.isEligible(
                VOTERS, registry.nonPersistentStakeFraction(mediumPool[i]).orElseThrow(), sigmaEid);
        if (ok == wantEligible) {
          return new Found(eid, i);
        }
      }
    }
    throw new IllegalStateException("no medium with eligibility=" + wantEligible);
  }

  private static LeiosVote whalePersistentVote(byte[] eid) {
    int id = registry.persistentVoterId(pool(WHALE_TAG)).orElseThrow();
    return new LeiosVote.Persistent(eid, id, EB, BlsVote.signVoteMessage(whaleSk, eid, EB));
  }

  private static LeiosVote nonPersistentVote(int medium, byte[] eid) {
    return new LeiosVote.NonPersistent(
        eid,
        mediumPool[medium],
        BlsVote.signEligibility(mediumSk[medium], eid),
        EB,
        BlsVote.signVoteMessage(mediumSk[medium], eid, EB));
  }

  private static byte[] eid(int seed) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  private static byte[] ebHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 13 + i);
    }
    return b;
  }

  private static byte[] pool(int tag) {
    byte[] b = new byte[28];
    b[0] = (byte) tag;
    b[1] = (byte) (tag >> 8);
    return b;
  }
}
