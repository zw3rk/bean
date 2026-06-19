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
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate.NonPersistentSigner;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The full <b>mixed Fait-Accompli</b> certificate verification path ({@link
 * EbCertVerifier#verifyFa}) — a {@link LeiosRegistry} with one persistent whale and several
 * non-persistent medium pools, where the non-persistent signers must win {@link LeiosSortition}.
 * Mirrors the reference {@code cert.rs::verify_cert} round trip (a cert built with {@link
 * BlsVote#aggregateSignatures} as {@code sigma_tilde_m}, the non-persistent {@code sigma_eid}s
 * carried per-pool, {@code sigma_tilde_eid} recomputed at verify).
 */
final class EbCertVerifierFaTest {

  private static final int VOTERS = 3; // small committee target ⇒ whale persistent, mediums not
  private static final int MEDIUMS = 4; // each holds 1/4 of the non-persistent stake
  private static final int WHALE_TAG = 0xCE;
  private static final int UNREGISTERED_TAG = 0xEE;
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
  void splitIsOnePersistentWhalePlusNonPersistentMediums() {
    assertEquals(1, registry.persistentCount(), "the whale is the sole persistent voter");
    assertEquals(0, registry.persistentVoterId(pool(WHALE_TAG)).orElseThrow());
    for (int i = 0; i < MEDIUMS; i++) {
      assertTrue(
          registry.nonPersistentStakeFraction(mediumPool[i]).isPresent(),
          "each medium is a non-persistent candidate");
    }
  }

  @Test
  void mixedCertificateWithAnEligibleSignerVerifies() {
    Eligible e = find(true);
    LeiosCertificate cert = buildCert(e.eid(), List.of(e.medium()));
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, e.eid(), 1, 2);
    assertTrue(r.valid(), () -> "mixed cert should verify: " + r.reason());
  }

  @Test
  void persistentOnlyCertificateVerifiesViaTheFaPath() {
    byte[] eid = eid(1);
    // Only the whale signs; verifyFa takes the fastAggregateVerifyLeios (pure) branch.
    byte[] whaleSigmaM = BlsVote.signVoteMessage(whaleSk, eid, EB);
    LeiosCertificate cert = new LeiosCertificate(eid, EB, List.of(0), List.of(), whaleSigmaM);
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, eid, 1, 2);
    assertTrue(r.valid(), () -> "persistent-only cert via verifyFa: " + r.reason());
  }

  @Test
  void rejectsAnIneligibleNonPersistentSigner() {
    Eligible e = find(false); // a medium that did NOT win sortition for this eid
    LeiosCertificate cert = buildCert(e.eid(), List.of(e.medium()));
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, e.eid(), 1, 2);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("sortition"), () -> "reason: " + r.reason());
  }

  @Test
  void rejectsWrongEidAndEb() {
    Eligible e = find(true);
    LeiosCertificate cert = buildCert(e.eid(), List.of(e.medium()));
    assertFalse(EbCertVerifier.verifyFa(registry, cert, EB, eid(123), 1, 2).valid(), "wrong eid");
    assertFalse(
        EbCertVerifier.verifyFa(registry, cert, ebHash(99), e.eid(), 1, 2).valid(), "wrong eb");
  }

  @Test
  void rejectsAnUnregisteredNonPersistentPool() {
    Eligible e = find(true);
    byte[] sigmaEid = BlsVote.signEligibility(mediumSk[e.medium()], e.eid());
    byte[] whaleSigmaM = BlsVote.signVoteMessage(whaleSk, e.eid(), EB);
    byte[] medSigmaM = BlsVote.signVoteMessage(mediumSk[e.medium()], e.eid(), EB);
    byte[] agg = BlsVote.aggregateSignatures(List.of(whaleSigmaM, medSigmaM));
    LeiosCertificate cert =
        new LeiosCertificate(
            e.eid(),
            EB,
            List.of(0),
            List.of(new NonPersistentSigner(pool(UNREGISTERED_TAG), sigmaEid)),
            agg);
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, e.eid(), 1, 2);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("registered"), () -> "reason: " + r.reason());
  }

  @Test
  void rejectsBelowQuorum() {
    Eligible e = find(true);
    LeiosCertificate cert = buildCert(e.eid(), List.of(e.medium()));
    // signed stake = whale(1000) + one medium(200) = 1200 of 1800; demand 999/1000.
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(registry, cert, EB, e.eid(), 999, 1000);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("quorum"), () -> "reason: " + r.reason());
  }

  // ---- helpers --------------------------------------------------------------

  /** A medium pool and election id whose sortition outcome matches {@code wantEligible}. */
  private record Eligible(byte[] eid, int medium) {}

  private static Eligible find(boolean wantEligible) {
    for (int e = 0; e < 256; e++) {
      byte[] eid = eid(e);
      for (int i = 0; i < MEDIUMS; i++) {
        byte[] sigmaEid = BlsVote.signEligibility(mediumSk[i], eid);
        boolean ok =
            LeiosSortition.isEligible(
                VOTERS, registry.nonPersistentStakeFraction(mediumPool[i]).orElseThrow(), sigmaEid);
        if (ok == wantEligible) {
          return new Eligible(eid, i);
        }
      }
    }
    throw new IllegalStateException("no medium with eligibility=" + wantEligible + " found");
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
