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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosRegistry;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate.NonPersistentSigner;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-09 (2026-08-17 pre-publication review) — <b>one committee member must not be able to forge
 * a quorum certificate by naming itself repeatedly.</b>
 *
 * <p>{@code persistent_voters} is a CBOR list and {@code LeiosCertificate.decode} imposes no
 * uniqueness. Both halves of verification accumulate <em>per element</em>: {@code
 * LeiosCommittee.signedStake} sums stake per listed id, and the BLS check aggregates the listed
 * public keys by addition. So a member holding stake {@code s < τ·total} could list its own id
 * {@code k} times and submit {@code aggregated_vote_sig = k·σ₁}: the weight reaches {@code k·s} and
 * the pairing identity {@code e(k·σ₁, g₂) = e(H(m), k·pk)} still holds. Both tests below assert the
 * aggregate signature really does verify, so it is clear that the cryptography is not what refuses
 * the certificate — the distinctness check is.
 *
 * <p>Latent today (the live Musashi path is the bitfield {@code LeiosVoteTally.verify}, which cannot
 * express a duplicate) but this is the published CIP-0164 §5 verification API.
 */
final class Regression_ahigh09_duplicate_signer_quorum {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  // ---- the persistent-only committee path (EbCertVerifier.verify) ---------------------------

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static byte[] eid(int seed) {
    return new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) seed};
  }

  /** The 5-pool committee of {@code EbCertVerifierTest}: seats hold 20,40,60,80,100 (total 300). */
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

  /** A certificate naming exactly {@code signers} (repeats included), with its true aggregate. */
  private static LeiosCertificate certify(
      List<BigInteger> sks, List<Integer> signers, byte[] eid, byte[] ebHash) {
    List<byte[]> sigmaMs = new ArrayList<>();
    for (int id : signers) {
      sigmaMs.add(BlsVote.signVoteMessage(sks.get(id), eid, ebHash));
    }
    return new LeiosCertificate(
        eid, ebHash, signers, List.of(), BlsVote.aggregateSignatures(sigmaMs));
  }

  /**
   * (−) The attack: seat 4 holds 100 of 300 — far below the 225 a 3/4 quorum needs — yet naming
   * itself three times with {@code 3·σ₄} both reaches the weight and satisfies the pairing check.
   */
  @Test
  void oneMemberNamedThreeTimesCannotForgeAQuorum() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(42);
    byte[] ebHash = new byte[32];
    LeiosCertificate forged = certify(sks, List.of(4, 4, 4), eid, ebHash);

    byte[] pk4 = publicKeys(sks).get(4);
    assertTrue(
        BlsVote.fastAggregateVerifyLeios(
            List.of(pk4, pk4, pk4), eid, ebHash, forged.aggregatedVoteSig()),
        "the k-scaled aggregate really does verify — only distinctness stops this");
    assertTrue(
        c.signedStake(List.of(4)) * 3 >= (c.totalActiveStake() * TAU_NUM) / TAU_DEN,
        "and the per-element weight really does reach quorum");

    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), forged, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid(), "a certificate naming one member three times must be refused");
    assertTrue(r.reason().contains("duplicate"), () -> "reason: " + r.reason());
  }

  /** (−) A duplicate hidden among genuine signers is refused too (not just an all-repeats list). */
  @Test
  void aDuplicateAmongGenuineSignersIsRefused() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(43);
    byte[] ebHash = new byte[32];
    LeiosCertificate forged = certify(sks, List.of(2, 3, 4, 4), eid, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), forged, ebHash, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid());
    assertTrue(r.reason().contains("duplicate"), () -> "reason: " + r.reason());
  }

  /** (+) The genuine quorum — three DISTINCT seats, 240 of 300 — still verifies. */
  @Test
  void aGenuineDistinctQuorumStillVerifies() {
    LeiosCommittee c = committee();
    List<BigInteger> sks = secretKeys(c);
    byte[] eid = eid(44);
    byte[] ebHash = new byte[32];
    LeiosCertificate cert = certify(sks, List.of(2, 3, 4), eid, ebHash);
    EbCertVerifier.Result r =
        EbCertVerifier.verify(c, publicKeys(sks), cert, ebHash, eid, TAU_NUM, TAU_DEN);
    assertTrue(r.valid(), r.reason());
  }

  // ---- the mixed Fait-Accompli path (EbCertVerifier.verifyFa) -------------------------------

  private static final int VOTERS = 3;
  private static final int MEDIUMS = 4;
  private static final byte[] EB = ebHash(7);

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

  private static byte[] faEid(int seed) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  /** The {@code EbCertVerifierFaTest} registry: one 1000-stake persistent whale + 4×200 mediums. */
  private static Fa fa() {
    BigInteger whaleSk = BlsVote.secretKeyFromSeed("whale".getBytes());
    List<LeiosRegistry.Entry> entries = new ArrayList<>();
    entries.add(new LeiosRegistry.Entry(pool(0xCE), BlsVote.publicKey(whaleSk), 1000));
    BigInteger[] mediumSk = new BigInteger[MEDIUMS];
    byte[][] mediumPool = new byte[MEDIUMS][];
    for (int i = 0; i < MEDIUMS; i++) {
      mediumSk[i] = BlsVote.secretKeyFromSeed(("medium-" + i).getBytes());
      mediumPool[i] = pool(0x10 + i);
      entries.add(new LeiosRegistry.Entry(mediumPool[i], BlsVote.publicKey(mediumSk[i]), 200));
    }
    return new Fa(LeiosRegistry.make(entries, VOTERS), whaleSk, mediumSk, mediumPool);
  }

  private record Fa(
      LeiosRegistry registry, BigInteger whaleSk, BigInteger[] mediumSk, byte[][] mediumPool) {}

  /**
   * (−) The same attack on the CIP-0164 §5 mixed path: the whale holds 1000 of 1800 — below the
   * 1350 a 3/4 quorum needs — but naming persistent id 0 twice with {@code 2·σ_whale} reaches 2000.
   */
  @Test
  void aRepeatedPersistentIdCannotForgeAQuorumOnTheFaPath() {
    Fa f = fa();
    byte[] eid = faEid(1);
    byte[] sigmaM = BlsVote.signVoteMessage(f.whaleSk(), eid, EB);
    byte[] doubled = BlsVote.aggregateSignatures(List.of(sigmaM, sigmaM));
    byte[] pk = f.registry().persistentKey(0).orElseThrow();
    assertTrue(
        BlsVote.fastAggregateVerifyLeios(List.of(pk, pk), eid, EB, doubled),
        "the doubled aggregate really does verify — only distinctness stops this");

    LeiosCertificate forged = new LeiosCertificate(eid, EB, List.of(0, 0), List.of(), doubled);
    EbCertVerifier.Result r =
        EbCertVerifier.verifyFa(f.registry(), forged, EB, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid(), "a repeated persistent id must be refused");
    assertTrue(r.reason().contains("duplicate"), () -> "reason: " + r.reason());
  }

  /** (−) A non-persistent pool named twice is refused as well (both legs must be sets). */
  @Test
  void aRepeatedNonPersistentPoolIsRefusedOnTheFaPath() {
    Fa f = fa();
    // Any eid works: distinctness is checked before sortition, so no eligible-eid search is needed.
    byte[] eid = faEid(2);
    int medium = 0;
    byte[] sigmaEid = BlsVote.signEligibility(f.mediumSk()[medium], eid);
    byte[] whaleSigmaM = BlsVote.signVoteMessage(f.whaleSk(), eid, EB);
    byte[] medSigmaM = BlsVote.signVoteMessage(f.mediumSk()[medium], eid, EB);
    LeiosCertificate forged =
        new LeiosCertificate(
            eid,
            EB,
            List.of(0),
            List.of(
                new NonPersistentSigner(f.mediumPool()[medium], sigmaEid),
                new NonPersistentSigner(f.mediumPool()[medium], sigmaEid)),
            BlsVote.aggregateSignatures(List.of(whaleSigmaM, medSigmaM, medSigmaM)));
    EbCertVerifier.Result r =
        EbCertVerifier.verifyFa(f.registry(), forged, EB, eid, TAU_NUM, TAU_DEN);
    assertFalse(r.valid(), "a repeated non-persistent pool must be refused");
    assertTrue(r.reason().contains("duplicate"), () -> "reason: " + r.reason());
  }

  /** (+) The genuine persistent-only certificate on the FA path still verifies (τ = 1/2). */
  @Test
  void aGenuineFaCertificateStillVerifies() {
    Fa f = fa();
    byte[] eid = faEid(3);
    byte[] sigmaM = BlsVote.signVoteMessage(f.whaleSk(), eid, EB);
    LeiosCertificate cert = new LeiosCertificate(eid, EB, List.of(0), List.of(), sigmaM);
    EbCertVerifier.Result r = EbCertVerifier.verifyFa(f.registry(), cert, EB, eid, 1, 2);
    assertTrue(r.valid(), r.reason());
  }
}
