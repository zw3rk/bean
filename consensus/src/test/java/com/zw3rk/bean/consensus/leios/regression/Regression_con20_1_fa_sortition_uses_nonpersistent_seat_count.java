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
package com.zw3rk.bean.consensus.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.FixedPoint;
import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.FaEbCertifier;
import com.zw3rk.bean.consensus.leios.LeiosRegistry;
import com.zw3rk.bean.consensus.leios.LeiosSortition;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate.NonPersistentSigner;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * CON20-1 — the Fait-Accompli non-persistent sortition must use the <b>non-persistent seat
 * count</b> ({@code n - n_persistent}), not the total committee target size {@code n}.
 *
 * <p>Both {@link FaEbCertifier#addVote} (via {@code addNonPersistent}) and {@link
 * EbCertVerifier#verifyFa} passed {@code registry.committeeSize()} to {@link
 * LeiosSortition#isEligible}, diverging from upstream {@code ouroboros-leios} {@code
 * crypto-benchmarks.rs/src/vote.rs:123, 146} ({@code let nonpersistent_voters = reg.voters -
 * reg.persistent_id.len()}). The inflated seat count makes {@code voter_check} strictly more
 * permissive, so a non-persistent signer whose {@code sigma_eid} wins under {@code n} but loses
 * under {@code n - n_persistent} was wrongly accepted on both the producer and verifier sides.
 *
 * <p>Registry below: one 1000-stake whale (persistent) + four 200-stake mediums (non-persistent
 * candidates), target committee size {@code VOTERS = 3}, so {@code committeeSize() == 3}, {@code
 * persistentCount() == 1}, the non-persistent seat count is {@code 2}, and each medium holds {@code
 * 1/4} of the non-persistent stake.
 */
final class Regression_con20_1_fa_sortition_uses_nonpersistent_seat_count {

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
  void registryShapeIsOnePersistentWhaleAndTwoNonPersistentSeats() {
    assertEquals(3, registry.committeeSize());
    assertEquals(1, registry.persistentCount());
    assertEquals(2, registry.committeeSize() - registry.persistentCount());
    FixedPoint quarter = FixedPoint.ofRational(BigInteger.ONE, BigInteger.valueOf(4));
    for (int i = 0; i < MEDIUMS; i++) {
      Optional<FixedPoint> fraction = registry.nonPersistentStakeFraction(mediumPool[i]);
      assertTrue(fraction.isPresent(), "each medium is a non-persistent candidate");
      assertEquals(0, fraction.get().compareTo(quarter), "each medium holds 1/4 of the stake");
    }
  }

  /**
   * (−) A vote that wins sortition only under the inflated total seat count {@code n = 3} must be
   * refused: {@code addVote} returns {@code false} and a certificate naming that signer fails
   * {@code verifyFa} with a sortition reason.
   */
  @Test
  void voteEligibleOnlyUnderTheInflatedSeatCountIsRejected() {
    Found split = findSplit();
    // The split itself: eligible under n=3, ineligible under n-n_persistent=2.
    assertTrue(
        LeiosSortition.isEligible(3, fraction(split.medium()), sigmaEid(split)),
        "wins voterCheck under the inflated total committee size 3");
    assertFalse(
        LeiosSortition.isEligible(2, fraction(split.medium()), sigmaEid(split)),
        "loses voterCheck under the non-persistent seat count 2");

    FaEbCertifier certifier = new FaEbCertifier(registry, split.eid(), EB, 1, 2);
    assertFalse(
        certifier.addVote(nonPersistentVote(split.medium(), split.eid())),
        "a non-persistent vote that loses sortition under n - n_persistent must be refused");

    LeiosCertificate cert = buildCert(split.eid(), List.of(split.medium()));
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, split.eid(), 1, 2);
    assertFalse(r.valid(), "a cert naming that signer must be refused");
    assertTrue(r.reason().contains("sortition"), () -> "reason: " + r.reason());
  }

  /**
   * (+) A vote that wins sortition under the non-persistent seat count {@code 2} is still accepted:
   * {@code addVote} takes it and the resulting mixed certificate verifies.
   */
  @Test
  void voteEligibleUnderTheNonPersistentSeatCountIsAccepted() {
    Found eligible = findEligibleUnder(2);
    assertTrue(
        LeiosSortition.isEligible(2, fraction(eligible.medium()), sigmaEid(eligible)),
        "wins voterCheck under the non-persistent seat count 2");

    FaEbCertifier certifier = new FaEbCertifier(registry, eligible.eid(), EB, 1, 2);
    assertTrue(certifier.addVote(whalePersistentVote(eligible.eid())));
    assertTrue(
        certifier.addVote(nonPersistentVote(eligible.medium(), eligible.eid())),
        "an eligible non-persistent vote must be accepted");
    assertTrue(certifier.hasQuorum());
    Optional<LeiosCertificate> cert = certifier.certificate();
    assertTrue(cert.isPresent());
    EbCertVerifier.Result r =
        EbCertVerifier.verifyFa(registry, cert.get(), EB, eligible.eid(), 1, 2);
    assertTrue(r.valid(), () -> "self-produced mixed cert must verify: " + r.reason());
  }

  // ---- helpers --------------------------------------------------------------

  private record Found(byte[] eid, int medium) {}

  /** First (eid, medium) pair eligible under {@code n = 3} but not under {@code 2}. */
  private static Found findSplit() {
    for (int e = 0; e < 256; e++) {
      byte[] eid = eid(e);
      for (int i = 0; i < MEDIUMS; i++) {
        byte[] sigmaEid = BlsVote.signEligibility(mediumSk[i], eid);
        FixedPoint f = fraction(i);
        if (LeiosSortition.isEligible(3, f, sigmaEid)
            && !LeiosSortition.isEligible(2, f, sigmaEid)) {
          return new Found(eid, i);
        }
      }
    }
    throw new IllegalStateException("no (eid, medium) pair splits eligibility 3 vs 2");
  }

  /** First (eid, medium) pair eligible under {@code seats}. */
  private static Found findEligibleUnder(int seats) {
    for (int e = 0; e < 256; e++) {
      byte[] eid = eid(e);
      for (int i = 0; i < MEDIUMS; i++) {
        byte[] sigmaEid = BlsVote.signEligibility(mediumSk[i], eid);
        if (LeiosSortition.isEligible(seats, fraction(i), sigmaEid)) {
          return new Found(eid, i);
        }
      }
    }
    throw new IllegalStateException("no (eid, medium) pair eligible under " + seats);
  }

  private static FixedPoint fraction(int medium) {
    return registry.nonPersistentStakeFraction(mediumPool[medium]).orElseThrow();
  }

  private static byte[] sigmaEid(Found f) {
    return BlsVote.signEligibility(mediumSk[f.medium()], f.eid());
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

  /** A mixed certificate: the whale (persistent id 0) plus the given non-persistent mediums. */
  private static LeiosCertificate buildCert(byte[] eid, List<Integer> mediums) {
    List<byte[]> sigmaMs = new ArrayList<>();
    sigmaMs.add(BlsVote.signVoteMessage(whaleSk, eid, EB));
    List<NonPersistentSigner> np = new ArrayList<>();
    for (int i : mediums) {
      np.add(new NonPersistentSigner(mediumPool[i], BlsVote.signEligibility(mediumSk[i], eid)));
      sigmaMs.add(BlsVote.signVoteMessage(mediumSk[i], eid, EB));
    }
    byte[] sigmaTildeM = BlsVote.aggregateSignatures(sigmaMs);
    int whaleId = registry.persistentVoterId(pool(WHALE_TAG)).orElseThrow();
    return new LeiosCertificate(eid, EB, List.of(whaleId), np, sigmaTildeM);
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
