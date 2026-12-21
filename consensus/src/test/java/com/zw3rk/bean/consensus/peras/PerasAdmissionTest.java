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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P4 admission pipeline: the cheap-to-expensive order is proven with counting spy verifiers —
 * oversized, malformed, out-of-window, future-slot, pruned, duplicate and rate-limited objects must
 * invoke <b>zero</b> crypto verifications; forged conflicts never raise {@code DUPLICATE_WINNER};
 * genuinely valid conflicts do (without crashing); missing epoch contexts defer without crashing.
 */
final class PerasAdmissionTest {

  @TempDir Path dir;

  /** Every cert store opened by a harness/test (L-1: closed in @AfterEach; locks must not leak). */
  private final java.util.List<PerasCertStore> openedStores = new java.util.ArrayList<>();

  @AfterEach
  void closeStores() {
    for (PerasCertStore store : openedStores) {
      try {
        store.close();
      } catch (java.io.IOException ignored) {
        // close is idempotent; a test that already closed its store lands here never
      }
    }
    openedStores.clear();
  }

  private static PerasBoostedBlock boostedAt(long slot) {
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) 0xBB);
    return PerasBoostedBlock.ofPoint(slot, hash);
  }

  private static PerasVote persistentVote(PerasCommittee committee, int seat, long round, PerasBoostedBlock boosted) {
    return PerasVoteVerifier.forgeVoteIfEligible(
            committee, seat, PerasP1TestSupport.secretKey(seat), new PerasRoundNo(round), boosted)
        .orElseThrow(() -> new AssertionError("persistent seat " + seat + " must forge"));
  }

  private static PerasCert certAt(long round, byte sigFill) {
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, sigFill);
    return new PerasCert(
        new PerasRoundNo(round),
        boostedAt(0),
        new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
        sig);
  }

  private record Harness(
      PerasCertStore certs,
      PerasVoteStore votes,
      PerasObjectAdmission admission,
      PerasMetrics metrics,
      AtomicInteger certCrypto,
      AtomicInteger voteCrypto,
      AtomicBoolean certValid,
      AtomicBoolean voteValid,
      AtomicInteger wakeups) {}

  private Harness harness(long currentRound, long minAdmissible, PerasPeerRateLimiter limiter)
      throws Exception {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10,
            new PerasRoundNo(1),
            new PerasRoundNo(1_000_000),
            committee,
            0L,
            90L);
    PerasEpochContextResolver resolver = new PerasEpochContextResolver(context);
    PerasVoteStore votes =
        new PerasVoteStore(
            round -> resolver.resolve(round).resolvedContext().filter(ctx -> ctx.contains(round)),
            10_000,
            10_000,
            1_000_000,
            new PerasRoundNo(currentRound));
    PerasCertStore certs = PerasCertStore.open(dir.resolve("certs-" + System.nanoTime()), PerasParams.DEFAULT_CONSENSUS);
    openedStores.add(certs);
    PerasMetrics metrics = new PerasMetrics();
    AtomicInteger certCrypto = new AtomicInteger();
    AtomicInteger voteCrypto = new AtomicInteger();
    AtomicBoolean certValid = new AtomicBoolean(true);
    AtomicBoolean voteValid = new AtomicBoolean(true);
    AtomicInteger wakeups = new AtomicInteger();
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            certs,
            votes,
            resolver,
            (ctx, cert) -> {
              certCrypto.incrementAndGet();
              return certValid.get();
            },
            (ctx, vote) -> {
              voteCrypto.incrementAndGet();
              return voteValid.get();
            },
            metrics,
            () -> new PerasRoundNo(currentRound),
            () -> new PerasRoundNo(minAdmissible),
            () -> 1_000L,
            limiter,
            wakeups::incrementAndGet);
    return new Harness(certs, votes, admission, metrics, certCrypto, voteCrypto, certValid, voteValid, wakeups);
  }

  private Harness harness(long currentRound, long minAdmissible) throws Exception {
    return harness(currentRound, minAdmissible, new PerasPeerRateLimiter(1_000, 0, () -> 0L));
  }

  @Test
  @Timeout(30)
  void oversizedFramesRejectedBeforeDecodeAndCrypto() throws Exception {
    Harness h = harness(10, 0);
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_SIZE,
        h.admission().admitCertEncoded("peer", new byte[PerasObjectAdmission.CERT_MAX_ENCODED_BYTES + 1]));
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_SIZE,
        h.admission().admitVoteEncoded("peer", new byte[PerasObjectAdmission.VOTE_MAX_ENCODED_BYTES + 1]));
    assertEquals(0, h.certCrypto().get());
    assertEquals(0, h.voteCrypto().get());
    assertEquals(1, h.metrics().rejectedCount(PerasMetrics.Kind.CERT, PerasMetrics.RejectReason.SIZE));
    assertEquals(1, h.metrics().rejectedCount(PerasMetrics.Kind.VOTE, PerasMetrics.RejectReason.SIZE));
  }

  @Test
  @Timeout(30)
  void malformedCborAndTrailingBitmapBitsRejectedPreCrypto() throws Exception {
    Harness h = harness(10, 0);
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_SYNTAX,
        h.admission().admitCertEncoded("peer", new byte[] {0x01, 0x02, 0x03}));
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_SYNTAX,
        h.admission().admitVoteEncoded("peer", new byte[] {0x7F, 0x00}));
    // Canonical-bitmap violation: maxIx=0 but the single byte sets bit 1 (a trailing bit).
    CborWriter w = new CborWriter(128);
    w.writeArrayHeader(4);
    w.writeUInt(5);
    w.writeArrayHeader(0); // boosted Origin
    w.writeArrayHeader(2); // voters
    w.writeArrayHeader(2).writeUInt(0).writeBytes(new byte[] {0x02}); // bitmap [0, 0b10]
    w.beginIndefiniteArray().writeBreak(); // no non-persistent sigs
    w.writeBytes(new byte[48]);
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_SYNTAX, h.admission().admitCertEncoded("peer", w.toByteArray()));
    assertEquals(0, h.certCrypto().get());
    assertEquals(0, h.voteCrypto().get());
  }

  @Test
  @Timeout(30)
  void outOfWindowRoundsRejectedPreCrypto() throws Exception {
    Harness h = harness(10, 6);
    PerasCommittee committee = PerasP1TestSupport.committee();
    // Future beyond current+1.
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_WINDOW,
        h.admission().admitVote("peer", persistentVote(committee, 0, 12, boostedAt(0))));
    // Too old (below min admissible 6).
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_WINDOW,
        h.admission().admitCert("peer", certAt(5, (byte) 0x11)));
    assertEquals(0, h.certCrypto().get());
    assertEquals(0, h.voteCrypto().get());
  }

  @Test
  @Timeout(30)
  void futureSlotRejectedPreCrypto() throws Exception {
    Harness h = harness(10, 0);
    PerasCommittee committee = PerasP1TestSupport.committee();
    // Round 5 starts at slot (5-1)*90 = 360; slot 361 is in its future (tweag#218).
    PerasVote futureVote = persistentVote(committee, 0, 5, boostedAt(361));
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_FUTURE_SLOT, h.admission().admitVote("peer", futureVote));
    PerasCert futureCert =
        new PerasCert(
            new PerasRoundNo(5),
            boostedAt(361),
            certAt(5, (byte) 0x11).voters(),
            certAt(5, (byte) 0x11).signature());
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_FUTURE_SLOT, h.admission().admitCert("peer", futureCert));
    assertEquals(0, h.certCrypto().get());
    assertEquals(0, h.voteCrypto().get());
    assertTrue(
        h.metrics().prometheus().contains("bean_peras_admission_rejected_total{kind=\"vote\",reason=\"future_slot\"} 1"));
  }

  @Test
  @Timeout(30)
  void missingEpochContextDefersWithoutCryptoOrCrash() throws Exception {
    // An empty resolver resolves nothing; an in-window future-epoch round must defer cleanly.
    PerasEpochContextResolver empty = new PerasEpochContextResolver();
    PerasMetrics metrics = new PerasMetrics();
    AtomicInteger crypto = new AtomicInteger();
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            null,
            null,
            empty,
            (ctx, cert) -> {
              crypto.incrementAndGet();
              return true;
            },
            (ctx, vote) -> {
              crypto.incrementAndGet();
              return true;
            },
            metrics,
            () -> new PerasRoundNo(10),
            () -> new PerasRoundNo(0),
            () -> 0L,
            new PerasPeerRateLimiter(10, 0, () -> 0L),
            null);
    PerasCommittee committee = PerasP1TestSupport.committee();
    assertEquals(
        PerasObjectAdmission.Outcome.DEFERRED_NO_CONTEXT,
        admission.admitVote("peer", persistentVote(committee, 0, 11, boostedAt(0))));
    assertEquals(PerasObjectAdmission.Outcome.DEFERRED_NO_CONTEXT, admission.admitCert("peer", certAt(11, (byte) 1)));
    assertEquals(0, crypto.get());
  }

  @Test
  @Timeout(30)
  void duplicateIdenticalRejectedPreCryptoAndWakeupOnlyOnAdmit() throws Exception {
    Harness h = harness(10, 0);
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasVote vote = persistentVote(committee, 0, 5, boostedAt(0));
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_VOTE, h.admission().admitVote("peer", vote));
    assertEquals(1, h.voteCrypto().get());
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_DUPLICATE, h.admission().admitVote("peer", vote));
    assertEquals(1, h.voteCrypto().get(), "duplicate identical replays cost no crypto");

    PerasCert cert = certAt(5, (byte) 0x11);
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_CERT, h.admission().admitCert("peer", cert));
    assertEquals(1, h.certCrypto().get());
    assertEquals(1, h.wakeups().get(), "newly admitted cert must fire the re-selection wakeup");
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_DUPLICATE, h.admission().admitCert("peer", cert));
    assertEquals(1, h.certCrypto().get(), "identical cert replay must cost no crypto");
    assertEquals(1, h.wakeups().get(), "a duplicate must not fire the wakeup again");
  }

  @Test
  @Timeout(60)
  void prunedHistoricalCertRejectedPreCrypto() throws Exception {
    Harness h = harness(300, 0);
    // Fill the bounded pruned-summary window (256) with rounds 1..257, then prune them all:
    // the monotonic floor advances past round 1, so a conflicting round-1 cert is historical.
    for (long round = 1; round <= 257; round++) {
      h.certs().addCert(certAt(round, (byte) 0x11), round);
    }
    h.certs().pruneStrictlyBefore(1L); // boosted slot 0 < 1: every cert is summarised/pruned
    PerasCert conflicting = certAt(1, (byte) 0x22);
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_PRUNED, h.admission().admitCert("peer", conflicting));
    assertEquals(0, h.certCrypto().get(), "post-GC replay must cost no crypto");
  }

  @Test
  @Timeout(30)
  void rateLimitedFloodRejectsPreCrypto() throws Exception {
    AtomicLong clock = new AtomicLong(0);
    Harness h = harness(10, 0, new PerasPeerRateLimiter(2, 0, clock::get));
    PerasCommittee committee = PerasP1TestSupport.committee();
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_VOTE,
        h.admission().admitVote("flood-peer", persistentVote(committee, 0, 5, boostedAt(0))));
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_VOTE,
        h.admission().admitVote("flood-peer", persistentVote(committee, 1, 5, boostedAt(0))));
    assertEquals(2, h.voteCrypto().get());
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_RATE_LIMITED,
        h.admission().admitVote("flood-peer", persistentVote(committee, 2, 5, boostedAt(0))));
    assertEquals(2, h.voteCrypto().get(), "rate-limited submissions cost no crypto");
    // A different peer has its own bucket and is unaffected.
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_VOTE,
        h.admission().admitVote("honest-peer", persistentVote(committee, 2, 5, boostedAt(0))));
  }

  @Test
  @Timeout(30)
  void forgedConflictRaisesNoAlertButValidConflictDoes() throws Exception {
    Harness h = harness(10, 0);
    PerasCert canonical = certAt(5, (byte) 0x11);
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_CERT, h.admission().admitCert("peer", canonical));

    PerasCert conflicting = certAt(5, (byte) 0x99);
    h.certValid().set(false);
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_CRYPTO, h.admission().admitCert("peer", conflicting));
    assertEquals(0, h.metrics().duplicateWinnerAlerts(), "unverified forgery must never alert");
    assertTrue(h.certs().duplicateWinners().isEmpty(), "store must stay unpolluted");

    h.certValid().set(true);
    assertEquals(
        PerasObjectAdmission.Outcome.DUPLICATE_WINNER, h.admission().admitCert("peer", conflicting));
    assertEquals(1, h.metrics().duplicateWinnerAlerts());
    assertEquals(1, h.certs().duplicateWinners().size(), "valid conflict is quarantined as an alert");
    assertEquals(1, h.certs().size(), "canonical cert is retained");
  }

  @Test
  @Timeout(120)
  void genuineVotesAndCertAdmitThroughRealCrypto() throws Exception {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = boostedAt(0);
    var forged = PerasP1TestSupport.forgeBothNonPersistent(committee, boosted);
    long round = forged.roundNo().value();
    PerasCert genuine =
        PerasCertVerifier.forgeCert(
            List.of(
                persistentVote(committee, 0, round, boosted),
                persistentVote(committee, 1, round, boosted),
                forged.seat3(),
                forged.seat4()));

    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10, new PerasRoundNo(1), new PerasRoundNo(1_000_000), committee, 0L, 90L);
    PerasEpochContextResolver resolver = new PerasEpochContextResolver(context);
    PerasVoteStore votes =
        new PerasVoteStore(
            r -> resolver.resolve(r).resolvedContext().filter(ctx -> ctx.contains(r)),
            10_000,
            10_000,
            1_000_000,
            new PerasRoundNo(round));
    PerasCertStore certs = PerasCertStore.open(dir.resolve("real"), PerasParams.DEFAULT_CONSENSUS);
    openedStores.add(certs);
    AtomicInteger wakeups = new AtomicInteger();
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            certs,
            votes,
            resolver,
            PerasObjectAdmission.certVerifier(PerasParams.DEFAULT_CONSENSUS),
            PerasObjectAdmission.voteVerifier(),
            new PerasMetrics(),
            votes::currentRound,
            votes::minAdmissibleRound,
            () -> 5_000L,
            new PerasPeerRateLimiter(1_000, 0, () -> 0L),
            wakeups::incrementAndGet);

    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_VOTE,
        admission.admitVote("peer", persistentVote(committee, 0, round, boosted)));
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_CERT, admission.admitCert("peer", genuine));
    assertEquals(1, wakeups.get());

    // A second genuinely-valid cert for the same round (same voters, different boosted block)
    // must alert as DUPLICATE_WINNER through real crypto — and must not crash anything.
    PerasBoostedBlock otherBoosted = boostedAt(0);
    byte[] otherHash = new byte[32];
    java.util.Arrays.fill(otherHash, (byte) 0xCC);
    otherBoosted = PerasBoostedBlock.ofPoint(0, otherHash);
    PerasCert conflicting =
        PerasCertVerifier.forgeCert(
            List.of(
                persistentVote(committee, 0, round, otherBoosted),
                persistentVote(committee, 1, round, otherBoosted),
                PerasVoteVerifier.forgeVoteIfEligible(
                        committee, 3, PerasP1TestSupport.secretKey(3), forged.roundNo(), otherBoosted)
                    .orElseThrow(),
                PerasVoteVerifier.forgeVoteIfEligible(
                        committee, 4, PerasP1TestSupport.secretKey(4), forged.roundNo(), otherBoosted)
                    .orElseThrow()));
    assertEquals(PerasObjectAdmission.Outcome.DUPLICATE_WINNER, admission.admitCert("peer", conflicting));
    assertEquals(1, certs.duplicateWinners().size());
    assertEquals(1, wakeups.get(), "a quarantined conflict must not fire the admit wakeup");
  }

  @Test
  @Timeout(30)
  void statusSnapshotRoundTrips() throws Exception {
    Harness h = harness(10, 0);
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_CERT, h.admission().admitCert("peer", certAt(5, (byte) 0x11)));
    PerasCommittee committee = PerasP1TestSupport.committee();
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_VOTE,
        h.admission().admitVote("peer", persistentVote(committee, 0, 5, boostedAt(0))));
    PerasStatusSnapshot snapshot =
        PerasStatusSnapshot.snapshot(
            h.certs(), h.votes(), new PerasEpochContextResolver(
                new PerasEpochContextResolver.BoundedContext(
                    10, new PerasRoundNo(1), new PerasRoundNo(1_000_000), committee, 0L, 90L)),
            h.metrics(),
            () -> new PerasRoundNo(10),
            () -> new PerasRoundNo(0));
    assertEquals(new PerasRoundNo(5), snapshot.latestCertRound().orElseThrow());
    assertEquals(1, snapshot.certCount());
    assertEquals(1, snapshot.voteCount());
    assertEquals(h.certs().weightSnapshot().fingerprint(), snapshot.weightSnapshotFingerprint());
    assertEquals(snapshot, PerasStatusSnapshot.decode(snapshot.encode()));
    assertTrue(h.metrics().prometheus().contains("bean_peras_certs_admitted_total 1"));
    assertTrue(h.metrics().prometheus().contains("bean_peras_latest_cert_round 5"));
  }

  @Test
  @Timeout(30)
  void encodedEntryPointsAdmitIdentically() throws Exception {
    Harness h = harness(10, 0);
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasVote vote = persistentVote(committee, 0, 5, boostedAt(0));
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_VOTE, h.admission().admitVoteEncoded("peer", vote.encode()));
    assertEquals(
        PerasObjectAdmission.Outcome.ADMITTED_CERT,
        h.admission().admitCertEncoded("peer", certAt(5, (byte) 0x11).encode()));
  }

  // ---- L-3/H-1: rate limiter validation, bound, removePeerIfFull; M-2 closed store ----

  @Test
  @Timeout(30)
  void rateLimiterRejectsNonFiniteAndBoundsTrackedPeers() {
    assertThrows(
        IllegalArgumentException.class, () -> new PerasPeerRateLimiter(Double.NaN, 1, () -> 0L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new PerasPeerRateLimiter(1, Double.POSITIVE_INFINITY, () -> 0L));
    assertThrows(
        IllegalArgumentException.class, () -> new PerasPeerRateLimiter(0.5, 1, () -> 0L));

    PerasPeerRateLimiter bounded = new PerasPeerRateLimiter(1, 0, () -> 0L);
    for (int i = 0; i < 5_000; i++) {
      bounded.tryAcquire("peer-" + i);
    }
    assertTrue(
        bounded.trackedPeers() <= PerasPeerRateLimiter.MAX_TRACKED_PEERS,
        "bucket map must stay bounded, got " + bounded.trackedPeers());
  }

  @Test
  @Timeout(30)
  void removePeerIfFullKeepsDepletedBucket() {
    AtomicLong now = new AtomicLong();
    PerasPeerRateLimiter limiter = new PerasPeerRateLimiter(2, 1, now::get);
    assertTrue(limiter.tryAcquire("attacker"));
    assertTrue(limiter.tryAcquire("attacker"));
    assertFalse(limiter.tryAcquire("attacker"), "burst of 2 spent");
    assertFalse(limiter.removePeerIfFull("attacker"), "depleted bucket must survive disconnect");
    assertEquals(1, limiter.trackedPeers());
    now.addAndGet(2_000_000_000L); // 2 s at 1/s refills the burst of 2
    assertTrue(limiter.removePeerIfFull("attacker"), "refilled bucket is evictable");
    assertEquals(0, limiter.trackedPeers());
  }

  @Test
  @Timeout(30)
  void churnLeavesNoLeakedStateAndReconnectedPeerEvictsFifo() {
    // NEW HIGH-3 regression: 10,000 acquire/refill/remove cycles leave no tracked state.
    AtomicLong churnNow = new AtomicLong();
    PerasPeerRateLimiter churn = new PerasPeerRateLimiter(2, 1, churnNow::get);
    for (int i = 0; i < 10_000; i++) {
      assertTrue(churn.tryAcquire("churn-peer"));
      churnNow.addAndGet(1_000_000_000L); // 1 s at 1/s refills the spent token back to full
      assertTrue(churn.removePeerIfFull("churn-peer"));
    }
    assertEquals(0, churn.trackedPeers(), "churn must not leak buckets");

    // Reconnected peer re-enters at the tail: overflow evicts older entries first, so the
    // freshly reconnected (depleted) bucket for "A" survives instead of being reset.
    AtomicLong now = new AtomicLong();
    PerasPeerRateLimiter limiter = new PerasPeerRateLimiter(1, 1, now::get);
    assertTrue(limiter.tryAcquire("A"));
    now.addAndGet(1_000_000_000L);
    assertTrue(limiter.removePeerIfFull("A"));
    for (int i = 0; i < PerasPeerRateLimiter.MAX_TRACKED_PEERS; i++) {
      assertTrue(limiter.tryAcquire("peer-" + i));
    }
    assertEquals(PerasPeerRateLimiter.MAX_TRACKED_PEERS, limiter.trackedPeers());
    assertTrue(limiter.tryAcquire("A"), "reconnect spends its only token, leaving it depleted");
    assertEquals(PerasPeerRateLimiter.MAX_TRACKED_PEERS, limiter.trackedPeers());
    for (int i = 0; i < 64; i++) {
      assertTrue(limiter.tryAcquire("new-peer-" + i));
    }
    assertEquals(PerasPeerRateLimiter.MAX_TRACKED_PEERS, limiter.trackedPeers());
    assertFalse(
        limiter.tryAcquire("A"),
        "reconnected A at tail must survive FIFO overflow with its depleted bucket intact");
    assertTrue(
        limiter.tryAcquire("peer-0"),
        "eldest peer-0 must have been evicted before reconnected A");
  }

  @Test
  @Timeout(30)
  void replayedCertConflictDedupesPreCryptoWithNoExtraMetric() throws Exception {
    Harness h = harness(10, 0);
    PerasCert canonical = certAt(5, (byte) 0x11);
    PerasCert conflicting = certAt(5, (byte) 0x99);
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_CERT, h.admission().admitCert("peer", canonical));
    int cryptoAfterCanonical = h.certCrypto().get();
    assertEquals(
        PerasObjectAdmission.Outcome.DUPLICATE_WINNER, h.admission().admitCert("peer", conflicting));
    assertEquals(1, h.metrics().duplicateWinnerAlerts(), "first valid conflict counted once");
    assertEquals(cryptoAfterCanonical + 1, h.certCrypto().get(), "first conflict proves itself");
    // M-3 / NEW LOW-2: replaying the SAME conflict is deduped pre-crypto (0 extra crypto),
    // refused as a duplicate, and must not increment the metric again.
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_DUPLICATE, h.admission().admitCert("peer", conflicting));
    assertEquals(cryptoAfterCanonical + 1, h.certCrypto().get(), "replay must cost zero crypto");
    assertEquals(1, h.metrics().duplicateWinnerAlerts(), "replay must not re-count the alert");
    assertEquals(1, h.certs().duplicateWinnerCount());
    // Store-level: a direct replay reports newlyRecorded=false.
    PerasCertStore.AddOutcome replay = h.certs().addCert(conflicting, 7L);
    assertEquals(PerasCertStore.AddOutcome.Status.DUPLICATE_WINNER, replay.status());
    assertFalse(replay.newlyRecorded(), "replayed conflict is not newly recorded");
  }

  @Test
  @Timeout(30)
  void replayedVoteEquivocationDedupesPreCryptoWithNoExtraMetric() throws Exception {
    Harness h = harness(10, 0);
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasVote first = persistentVote(committee, 0, 5, boostedAt(0));
    byte[] otherHash = new byte[32];
    java.util.Arrays.fill(otherHash, (byte) 0xCC);
    PerasVote conflicting =
        persistentVote(committee, 0, 5, PerasBoostedBlock.ofPoint(0, otherHash));
    assertEquals(PerasObjectAdmission.Outcome.ADMITTED_VOTE, h.admission().admitVote("peer", first));
    int cryptoAfterFirst = h.voteCrypto().get();
    assertEquals(
        PerasObjectAdmission.Outcome.EQUIVOCATION_RECORDED, h.admission().admitVote("peer", conflicting));
    assertEquals(1, h.metrics().voteEquivocations(), "first equivocation counted once");
    assertEquals(cryptoAfterFirst + 1, h.voteCrypto().get());
    // M-3 / NEW LOW-2: replay dedupes pre-crypto with no extra metric increment.
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_DUPLICATE, h.admission().admitVote("peer", conflicting));
    assertEquals(cryptoAfterFirst + 1, h.voteCrypto().get(), "replay must cost zero crypto");
    assertEquals(1, h.metrics().voteEquivocations(), "replay must not re-count");
    assertEquals(1, h.votes().equivocationCount());
    PerasVoteStore.AdmitOutcome replay = h.votes().admitOutcome(conflicting);
    assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, replay.admission());
    assertFalse(replay.newlyRecorded(), "replayed equivocation is not newly recorded");
  }

  @Test
  @Timeout(30)
  void closedCertStoreRejectsAsStoreOutcomeNeverThrows() throws Exception {
    Harness h = harness(10, 0);
    h.certs().close();
    assertEquals(
        PerasObjectAdmission.Outcome.REJECTED_STORE,
        h.admission().admitCert("peer", certAt(5, (byte) 0x11)));
  }

}
