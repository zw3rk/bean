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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasCertVerifier;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasOwnVoteWal;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasRational;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasWeight;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 boot restoration: {@code PerasDiffusionWiring.openSession} reopens the durable cert
 * store (rebuilding the weight snapshot BEFORE any follower/forge gate exists), reloads
 * active-round own votes from the WAL into the vote store (crash-between-fsync-and-diffuse
 * recovery with zero withholding), and the session's forge inclusion supplier follows {@code
 * PerasCertInclusion} (empty in steady state, the latest cert in cooldown).
 */
class PerasBootRestoreTest {

  private static final PerasParams PARAMS =
      new PerasParams(
          2, 3, 90, 487, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
  private static final long[] STAKES = {400, 350, 150, 60, 40};

  @AfterEach
  void clearStatics() {
    ProducerWiring.setPerasCertSupplierForForge(null);
    BlockValidator.installPerasCertEnforcement(false, null, null);
  }

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static PerasCommittee committee() {
    Nonce nonce = new Nonce(new byte[32]);
    Arrays.fill(nonce.value(), (byte) 0x5A);
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(poolId(i), BigInteger.valueOf(STAKES[i]), BlsVote.publicKey(secretKey(i))));
    }
    return PerasCommittee.of(0, nonce, entries, 5);
  }

  private static PerasEpochContextResolver resolver(PerasCommittee committee) {
    return new PerasEpochContextResolver(
        new PerasEpochContextResolver.BoundedContext(
            0, PerasRoundNo.ZERO, new PerasRoundNo(1000), committee, 0L, 90L));
  }

  private static byte[] hash32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static PerasCert certFor(PerasCommittee committee, long round, PerasBoostedBlock boosted) {
    List<PerasVote> votes = new ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, pool, secretKey(pool), new PerasRoundNo(round), boosted)
              .orElseThrow());
    }
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    assertTrue(new PerasCertVerifier(PARAMS).verify(committee, cert).valid());
    return cert;
  }

  /** Seed a peras dir exactly as a crashed previous boot would leave it, then return fingerprints. */
  private static long seedBootDir(Path dir, PerasCommittee committee, boolean withRound1Cert)
      throws Exception {
    long fingerprint;
    try (PerasCertStore certs = PerasCertStore.open(dir, PARAMS)) {
      certs.addCert(certs0(committee), 1L);
      if (withRound1Cert) {
        certs.addCert(certFor(committee, 1, PerasBoostedBlock.ofPoint(90, hash32(7))), 2L);
      }
      fingerprint = certs.weightSnapshot().fingerprint();
    }
    // Own vote for round 1, WAL-fsynced by the crashed boot, never diffused.
    try (PerasOwnVoteWal wal = PerasOwnVoteWal.open(dir.resolve("own-votes"))) {
      PerasVote own =
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, 0, secretKey(0), new PerasRoundNo(1), PerasBoostedBlock.ofPoint(90, hash32(7)))
              .orElseThrow();
      wal.recordOwnVote(poolId(0), own);
    }
    return fingerprint;
  }

  private static PerasCert certs0(PerasCommittee committee) {
    return certFor(committee, 0, PerasBoostedBlock.origin());
  }

  @Test
  void bootRestoresSnapshotAndWalVotesBeforeAnyGateSeesThem(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = resolver(committee);
    Path dir = tmp.resolve("peras");
    long fingerprintBefore = seedBootDir(dir, committee, true);

    PerasDiffusionWiring.Session session = PerasDiffusionWiring.openSession(dir, resolver, PARAMS);
    try {
      // Cert store reopened: snapshot rebuilt from the durable log, fingerprint identical.
      assertEquals(2, session.certStore().size());
      assertEquals(fingerprintBefore, session.certStore().weightSnapshot().fingerprint());
      assertEquals(
          new PerasRoundNo(1),
          session.certStore().latestCertSeen().orElseThrow().cert().roundNo());
      assertEquals(15L, session.certStore().weightSnapshot().weightOf(PerasBoostedBlock.ofPoint(90, hash32(7))));

      // WAL restoration: the crashed boot's round-1 own vote is back in the vote store —
      // zero withholding, and (by the WAL key) zero equivocation possible afterwards.
      assertEquals(1, session.restoredOwnVoteCount());
      assertTrue(session.voteStore().containsVote(new PerasRoundNo(1), 0));
      assertTrue(session.ownVoteWal() != null);

      // Steady state at round 3 (a cert for round 1 = curr-2 exists): inclusion stays empty.
      session.voteStore().advanceCurrentRound(new PerasRoundNo(3));
      assertTrue(session.forgeCertSupplier().get().isEmpty(), "steady state embeds no cert");

      // The ProducerWiring budget sees the same steady-state posture (absent segment only).
      ProducerWiring.setPerasCertSupplierForForge(session.forgeCertSupplier());
      assertEquals(
          1L,
          ProducerWiring.extraBodyBytesForForge(12, null, 300L)
              - 1L, // leios absent segment (1B) already counted; peras must add exactly its 1B absent
          "steady-state peras reserve is the absent segment");
    } finally {
      session.close();
    }
  }

  @Test
  void cooldownInclusionSuppliesLatestCertAfterTwoMissedRounds(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = resolver(committee);
    Path dir = tmp.resolve("peras-cooldown");
    // Only the round-0 cert exists; rounds 1-2 missed quorum.
    seedBootDir(dir, committee, false);

    PerasDiffusionWiring.Session session = PerasDiffusionWiring.openSession(dir, resolver, PARAMS);
    try {
      assertEquals(1, session.certStore().size());
      session.voteStore().advanceCurrentRound(new PerasRoundNo(3));
      Optional<PerasCert> included = session.forgeCertSupplier().get();
      assertTrue(included.isPresent(), "cooldown entry includes the latest cert");
      assertEquals(PerasRoundNo.ZERO, included.orElseThrow().roundNo());

      // And the encoded source ForgeLoop would splice carries exactly that cert.
      ProducerWiring.setPerasCertSupplierForForge(session.forgeCertSupplier());
      var encodedSource = ProducerWiring.perasCertForgeSource();
      assertTrue(encodedSource != null);
      assertTrue(encodedSource.apply(270L).isPresent());
      org.junit.jupiter.api.Assertions.assertArrayEquals(
          new com.zw3rk.bean.cbor.CborWriter().writeBytes(included.orElseThrow().encode()).toByteArray(), encodedSource.apply(270L).orElseThrow());
      // The pack budget now reserves the cert's real encoded length.
      long reserved = ProducerWiring.extraBodyBytesForForge(12, null, 270L);
      assertEquals(1L + new com.zw3rk.bean.cbor.CborWriter().writeBytes(included.orElseThrow().encode()).toByteArray().length, reserved);
      assertFalse(reserved == 2L, "budget must not be the absent-segment reserve in cooldown");
    } finally {
      session.close();
    }
  }
}
