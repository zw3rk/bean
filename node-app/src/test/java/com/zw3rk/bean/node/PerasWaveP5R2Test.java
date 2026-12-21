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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertVerifier;
import com.zw3rk.bean.consensus.peras.PerasCertVoters;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasObjectAdmission;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasRational;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasWeight;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 R2 regression gates (NEW C-1..C-3, H-1..H-2, M-1, L-1): branch-scoped cert monotonicity
 * at fold time, nonce-view-first epoch provisioning with curr→prev slide and tag-19 BLS keys, the
 * live round-clock/settled-GC tick, the shared arrival clock, TRUST checkpoint baseline seeding,
 * single-peer relay fork reorg boost, and the 4-entry slot latch.
 */
class PerasWaveP5R2Test {

  private static final PerasParams PARAMS =
      new PerasParams(
          2,
          3,
          90,
          100_000,
          30,
          new PerasWeight(15),
          PerasRational.of(3, 4),
          PerasRational.of(2, 100),
          5);
  private static final long[] STAKES = {400, 350, 150, 60, 40};

  @AfterEach
  void clearStatics() {
    ProducerWiring.clearPerasSlotLatch();
    ProducerWiring.setPerasCertSupplierForForge(null);
    var session = PerasDiffusionWiring.bootSession();
    if (session != null) {
      session.close();
    }
    PerasDiffusionWiring.clearBootSession();
  }

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] hash32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static PerasCommittee committee(long epoch) {
    Nonce nonce = new Nonce(hash32(0x5A));
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(
              poolId(i), BigInteger.valueOf(STAKES[i]), BlsVote.publicKey(secretKey(i))));
    }
    return PerasCommittee.of(epoch, nonce, entries, 5);
  }

  private static PerasEpochContextResolver resolver(PerasCommittee committee) {
    return new PerasEpochContextResolver(
        new PerasEpochContextResolver.BoundedContext(
            committee.epoch(), PerasRoundNo.ZERO, new PerasRoundNo(100_000), committee, 0L, 90L));
  }

  /** Cryptographically valid cert for {@code round} (seats 0,1,2 = 90% quorum, Origin boosted). */
  private static PerasCert validCert(PerasCommittee committee, long round) {
    List<PerasVote> votes = new ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee,
                  pool,
                  secretKey(pool),
                  new PerasRoundNo(round),
                  PerasBoostedBlock.origin())
              .orElseThrow());
    }
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    assertTrue(new PerasCertVerifier(PARAMS).verify(committee, cert).valid());
    return cert;
  }

  /** A decodable (not crypto-verified) cert carrying {@code round} — all the fold path reads. */
  private static PerasCert syntheticCert(long round) {
    return syntheticCert(round, PerasBoostedBlock.origin());
  }

  private static PerasCert syntheticCert(long round, PerasBoostedBlock boosted) {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(0, PerasVoteEligibilityProof.persistent());
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 3);
    return new PerasCert(new PerasRoundNo(round), boosted, new PerasCertVoters(voters), sig);
  }

  private static byte[] perasSegment(long round) {
    return new CborWriter().writeBytes(syntheticCert(round).encode()).toByteArray();
  }

  private static SyntheticLeiosBlocks.Built blockWithCert(
      long blockNo, long slot, byte[] prevHash, long certRound) {
    return SyntheticLeiosBlocks.v2Block(
        blockNo, slot, prevHash, null, false, null, List.of(), perasSegment(certRound));
  }

  private static LedgerStateTracker trackingTracker() {
    var tracker = new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    tracker.setPerasTrackingEnabled(true);
    return tracker;
  }

  // ---- NEW C-1: branch-scoped monotonicity at fold time --------------------------------------

  @Test
  void c1CompetingForkFoldsAfterRollbackButRegressingBranchBlocksAreRefused() {
    var tracker = trackingTracker();
    // Adopted fork A: cert 5 at slot 100, cert 10 at slot 110.
    var a1 = blockWithCert(1, 100, hash32(1), 5);
    tracker.applyBlock(new LedgerPoint(100, a1.headerHash()), a1.block());
    var a2 = blockWithCert(2, 110, a1.headerHash(), 10);
    tracker.applyBlock(new LedgerPoint(110, a2.headerHash()), a2.block());
    assertEquals(Optional.of(new PerasRoundNo(10)), tracker.latestPerasCertOnChainRound());

    // Competing fork B diverging after slot 100 (ancestor latest = 5): its cert-10 block —
    // equal to the ADOPTED tip's round, which fetch-time validation must not judge — folds
    // cleanly once the fork point rollback anchors the branch.
    tracker.rollbackTo(new LedgerPoint(100, a1.headerHash()));
    assertEquals(Optional.of(new PerasRoundNo(5)), tracker.latestPerasCertOnChainRound());
    var b1 = blockWithCert(2, 120, a1.headerHash(), 10);
    tracker.applyBlock(new LedgerPoint(120, b1.headerHash()), b1.block());
    assertEquals(Optional.of(new PerasRoundNo(10)), tracker.latestPerasCertOnChainRound());

    // Adversarial continuation on the SAME branch: cert 9 regresses against branch latest 10.
    var b2 = blockWithCert(3, 130, b1.headerHash(), 9);
    var refused =
        assertThrows(
            IllegalStateException.class,
            () -> tracker.applyBlock(new LedgerPoint(130, b2.headerHash()), b2.block()));
    assertTrue(refused.getMessage().contains("monotonicity"), refused.getMessage());
    assertEquals(Optional.of(new PerasRoundNo(10)), tracker.latestPerasCertOnChainRound());
    assertEquals(120L, tracker.appliedPointLockFree().orElseThrow().slot());

    // Same-round duplicate on the branch is refused too.
    var b2same = blockWithCert(3, 130, b1.headerHash(), 10);
    assertThrows(
        IllegalStateException.class,
        () -> tracker.applyBlock(new LedgerPoint(130, b2same.headerHash()), b2same.block()));

    // Direct extension with a regressing cert is refused.
    var direct = trackingTracker();
    var d1 = blockWithCert(1, 100, hash32(1), 5);
    direct.applyBlock(new LedgerPoint(100, d1.headerHash()), d1.block());
    var d2 = blockWithCert(2, 110, d1.headerHash(), 5);
    assertThrows(
        IllegalStateException.class,
        () -> direct.applyBlock(new LedgerPoint(110, d2.headerHash()), d2.block()));
  }

  // ---- NEW C-2: nonce view first, snapshot fallback gated, curr→prev slide, tag-19 keys ------

  private static EpochNonceView fakeNonceView(Map<Long, byte[]> byEpoch) {
    return new EpochNonceView() {
      @Override
      public long currentEpoch() {
        return Long.MIN_VALUE;
      }

      @Override
      public byte[] forEpoch(long epoch) {
        return byEpoch.get(epoch);
      }

      @Override
      public byte[] nextEpochNonce() {
        return null;
      }

      @Override
      public long networkTipSlot() {
        return Long.MIN_VALUE;
      }
    };
  }

  @Test
  void c2NoncesComeFromViewFirstAndSnapshotOnlyAtSnapshotEpoch() {
    var view = fakeNonceView(Map.of(5L, hash32(7), 4L, hash32(8)));
    byte[] garbage = {(byte) 0xFF, 0x01};
    // View serves the epoch: the (garbage) snapshot bytes are never the source.
    var nonces = LedgerStage.resolvePerasNonces(5L, garbage, 5L, view);
    assertEquals(7, nonces[0].value()[0] & 0xFF);
    assertEquals(8, nonces[1].value()[0] & 0xFF);
    // Past the snapshot epoch with no view coverage: no stale snapshot nonce leaks forward.
    var later = LedgerStage.resolvePerasNonces(6L, garbage, 5L, view);
    assertEquals(null, later[0]);
  }

  @Test
  void c2PoolLeiosKeysSeatPoolsWithoutPoolParamKeys() {
    byte[] key96 = new byte[96];
    Arrays.fill(key96, (byte) 9);
    var keys =
        LedgerStage.perasBlsKeysByPool(
            Map.of(), Map.of("aabb", new LedgerState.LeiosKeyState(key96, new byte[48], 3L)));
    assertTrue(keys.containsKey("aabb"));
    assertEquals(96, keys.get("aabb").length);
  }

  @Test
  void c2ProvisionSlidesCurrToPrevOnForwardTransition(@TempDir Path dir) throws Exception {
    var resolver = new PerasEpochContextResolver();
    var session = PerasDiffusionWiring.openSession(dir, resolver, PARAMS);
    try {
      var ctx0 =
          new PerasEpochContextResolver.BoundedContext(
              0, PerasRoundNo.ZERO, new PerasRoundNo(1000), committee(0), 0L, 90L);
      var ctx1 =
          new PerasEpochContextResolver.BoundedContext(
              1, new PerasRoundNo(1000), new PerasRoundNo(2000), committee(1), 90_000L, 90L);
      session.provisionEpochContexts(ctx0, null);
      // Forward +1 with no authored prev: curr(0) must SLIDE to prev, not be wiped.
      session.provisionEpochContexts(ctx1, null);
      var snap = resolver.snapshot();
      assertEquals(1L, snap.curr().orElseThrow().epoch());
      assertEquals(0L, snap.prev().orElseThrow().epoch(), "epoch 0 slid into prev");
    } finally {
      session.close();
    }
  }

  // ---- NEW C-3: live round clock + settled-tip GC tick ----------------------------------------

  @Test
  void c3LiveTickAdvancesRoundPastBootAndPrunesSettled(@TempDir Path dir) throws Exception {
    var committee = committee(0);
    var session = PerasDiffusionWiring.openSession(dir, resolver(committee), PARAMS);
    try {
      var tracker = trackingTracker();
      session.certStore().addCert(syntheticCert(1), 1L);
      tracker.recordPerasCertOnChain(new LedgerPoint(100, hash32(3)), new PerasRoundNo(1));

      // Before the tick: round-3 cert is outside the frozen boot window.
      assertEquals(
          PerasObjectAdmission.Outcome.REJECTED_WINDOW,
          session.admission().admitCert("peer", validCert(committee, 3)));

      var lastPruned = new AtomicLong(-1L);
      // Tip slot 270 at 90-slot rounds is round 3; settled 200 prunes round 1 at both stores.
      LedgerStage.drivePerasLiveTick(session, tracker, 270L, 200L, lastPruned);
      assertEquals(new PerasRoundNo(3), session.voteStore().currentRound());
      assertFalse(session.certStore().certIds().contains(new PerasRoundNo(1)), "cert pruned");
      assertEquals(
          Optional.of(new PerasRoundNo(1)), tracker.settledPerasCertOnChainRound(), "compacted");

      // After the tick the same round-3 cert is admitted (not REJECTED_WINDOW).
      assertEquals(
          PerasObjectAdmission.Outcome.ADMITTED_CERT,
          session.admission().admitCert("peer", validCert(committee, 3)));
    } finally {
      session.close();
    }
  }

  // ---- NEW H-1: one shared arrival clock -------------------------------------------------------

  @Test
  void h1SessionArrivalClockDrivesAdmissionTimestamps(@TempDir Path dir) throws Exception {
    var committee = committee(0);
    // 3-arg openSession: arrivalRelativeNanos == null (the disconnected-cell reproducer).
    var session = PerasDiffusionWiring.openSession(dir, resolver(committee), PARAMS);
    try {
      session.setChainArrivalSlot(7L);
      assertEquals(
          PerasObjectAdmission.Outcome.ADMITTED_CERT,
          session.admission().admitCert("peer", validCert(committee, 0)));
      assertEquals(
          7_000_000_000L,
          session.certStore().cert(new PerasRoundNo(0)).orElseThrow().arrivalRelativeNanos(),
          "chain-arrival slot reaches admission (not the orphaned 0L cell)");

      session.setArrivalRelativeNanos(() -> 123_456L);
      assertEquals(
          PerasObjectAdmission.Outcome.ADMITTED_CERT,
          session.admission().admitCert("peer", validCert(committee, 1)));
      assertEquals(
          123_456L,
          session.certStore().cert(new PerasRoundNo(1)).orElseThrow().arrivalRelativeNanos(),
          "setArrivalRelativeNanos reaches admission through the shared ref");
    } finally {
      session.close();
    }
  }

  // ---- NEW H-2: TRUST checkpoint baseline seeding
  // ------------------------------------------------

  @Test
  void h2CheckpointRoundSeedsTrackerBaselineOnResume() {
    var restored = new LedgerState();
    restored.setPerasLatestCertOnChainRoundForCheckpoint(java.util.OptionalLong.of(42L));
    var tracker = trackingTracker();
    // The restored checkpoint state is the tracker's ledger state on a TRUST resume.
    var resumed = new LedgerStateTracker(restored, EpochSchedule.forNetwork("preview"));
    resumed.setPerasTrackingEnabled(true);
    FullNodeMain.seedPerasCertBaselineFromCheckpoint(resumed);
    assertEquals(Optional.of(new PerasRoundNo(42)), resumed.latestPerasCertOnChainRound());

    var origin = new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    origin.setPerasTrackingEnabled(true);
    FullNodeMain.seedPerasCertBaselineFromCheckpoint(origin);
    assertEquals(Optional.empty(), origin.latestPerasCertOnChainRound(), "Origin stays empty");
    assertEquals(Optional.empty(), tracker.latestPerasCertOnChainRound());
  }

  // ---- NEW M-1: single-peer relay fork reorg honours the boot session ---------------------------

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  @Test
  void m1SinglePeerRelayForkReorgUsesBootSessionSnapshot(@TempDir Path dir) throws Exception {
    var session =
        PerasDiffusionWiring.openSession(dir.resolve("peras"), resolver(committee(0)), PARAMS);
    var registration = PerasDiffusionWiring.armBootSession(session);
    ChainDb chainDb = null;
    try {
      var boosted = PerasBoostedBlock.ofPoint(0, hash32(9));
      session.certStore().addCert(syntheticCert(0, boosted), 1L);
      chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
      var reorg = NodeFollower.newForkReorg(chainDb, new NoopSink(), null, null);
      assertEquals(15L, reorg.perasWeightSnapshot().weightOf(boosted));
    } finally {
      registration.close();
      if (chainDb != null) {
        chainDb.close();
      }
      session.close();
      PerasDiffusionWiring.clearBootSession();
    }
  }

  // ---- R3 M-1: re-provisioning the same curr epoch must preserve boot-provisioned prev ---------

  @Test
  void r3ReprovisionAtBootEpochPreservesPrevContext(@TempDir Path dir) throws Exception {
    var resolver = new PerasEpochContextResolver();
    var session = PerasDiffusionWiring.openSession(dir, resolver, PARAMS);
    try {
      var ctxPrev =
          new PerasEpochContextResolver.BoundedContext(
              3, new PerasRoundNo(3000), new PerasRoundNo(4000), committee(3), 270_000L, 90L);
      var ctxBoot =
          new PerasEpochContextResolver.BoundedContext(
              4, new PerasRoundNo(4000), new PerasRoundNo(5000), committee(4), 360_000L, 90L);
      // Snapshot boot at E_boot=4 provisions (curr=4, prev=3).
      session.provisionEpochContexts(ctxBoot, ctxPrev);
      assertEquals(3L, resolver.snapshot().prev().orElseThrow().epoch());
      // FinishStage re-provisions at E_boot with a nonce view serving 4 but not 3: prev is null
      // in the re-provision call — the boot-provisioned prev must survive, not be wiped.
      session.provisionEpochContexts(ctxBoot, null);
      var snap = resolver.snapshot();
      assertEquals(4L, snap.curr().orElseThrow().epoch());
      assertEquals(
          3L, snap.prev().orElseThrow().epoch(), "boot-provisioned prev survives re-provisioning");
    } finally {
      session.close();
    }
  }

  // ---- R3 H-2: --peers live-tick re-provision retry after the nonce publishes -------------------

  @Test
  void r3LiveTickReprovisionsWhenPeersNoncePublishesLate(@TempDir Path dir) throws Exception {
    var epochs = EpochSchedule.fromGenesis(100L);
    var state = new LedgerState();
    // Five stake pools (the Peras target committee size is 5) with BLS Leios keys.
    var stake = new java.util.HashMap<com.zw3rk.bean.ledger.conway.Credential, Long>();
    var delegations = new java.util.HashMap<com.zw3rk.bean.ledger.conway.Credential, byte[]>();
    var poolVrfs = new java.util.HashMap<String, byte[]>();
    var leiosKeys = new java.util.HashMap<String, LedgerState.LeiosKeyState>();
    long[] stakes = {400, 350, 150, 60, 40};
    for (int i = 0; i < 5; i++) {
      byte[] pool = new byte[28];
      Arrays.fill(pool, (byte) (0xA0 + i));
      String poolHex = java.util.HexFormat.of().formatHex(pool);
      var cred =
          com.zw3rk.bean.ledger.conway.Credential.keyHash(Arrays.copyOf(hash32(i + 1), 28));
      stake.put(cred, stakes[i]);
      delegations.put(cred, pool);
      poolVrfs.put(poolHex, hash32(0xB0 + i));
      leiosKeys.put(
          poolHex,
          new LedgerState.LeiosKeyState(BlsVote.publicKey(secretKey(i)), new byte[48], 0L));
    }
    var snap0 =
        new com.zw3rk.bean.ledger.conway.StakeSnapshot(stake, delegations, poolVrfs, null);
    state.seedSnapshots(snap0, snap0, snap0, 0L);
    state.seedPoolLeiosKeys(leiosKeys);
    var tracker = new LedgerStateTracker(state, epochs);
    tracker.setPerasTrackingEnabled(true);
    var session =
        PerasDiffusionWiring.openSession(dir, new PerasEpochContextResolver(), PARAMS);
    try {
      // --peers ordering: the tracker crosses into epoch 1 while LiveEpochNonce (here the mutable
      // fake view) has published nothing for epoch 1 yet — the first provisioning no-ops.
      var nonces = new java.util.HashMap<Long, byte[]>();
      nonces.put(0L, hash32(0x0A));
      session.setEpochNonceView(fakeNonceView(nonces));
      var announcer =
          SyntheticLeiosBlocks.v2Block(1, 50, hash32(1), null, false, null, List.of());
      tracker.applyBlock(new LedgerPoint(50, announcer.headerHash()), announcer.block());
      var lastPruned = new AtomicLong(-1L);
      // Boot provisioning at epoch 0 (nonce already published) converges the resolver to 0.
      LedgerStage.drivePerasLiveTick(session, tracker, 50L, -1L, lastPruned, epochs, null);
      assertEquals(0L, session.resolver().snapshot().curr().orElseThrow().epoch());
      var crosser =
          SyntheticLeiosBlocks.v2Block(
              2, 100, announcer.headerHash(), null, false, null, List.of());
      tracker.applyBlock(new LedgerPoint(100, crosser.headerHash()), crosser.block());
      assertEquals(1L, state.currentEpoch());
      LedgerStage.drivePerasLiveTick(session, tracker, 100L, -1L, lastPruned, epochs, null);
      assertEquals(
          0L,
          session.resolver().snapshot().curr().orElseThrow().epoch(),
          "no nonce for epoch 1 yet: provisioning defers, resolver stays on epoch 0");
      // Publish epoch 1's nonce (MultiPeerFollower's liveEpochNonce.set), then tick again.
      nonces.put(1L, hash32(0x0B));
      LedgerStage.drivePerasLiveTick(session, tracker, 100L, -1L, lastPruned, epochs, null);
      var converged = session.resolver().snapshot();
      assertEquals(1L, converged.curr().orElseThrow().epoch(), "resolver converges to epoch 1");
      assertEquals(0L, converged.prev().orElseThrow().epoch(), "epoch 0 slides into prev");

      // Cross-epoch rollback back to epoch 0 with epoch 0's nonce temporarily unpublished:
      // the tick retries and converges only once the nonce is published again.
      tracker.rollbackTo(new LedgerPoint(50, announcer.headerHash()));
      assertEquals(0L, state.currentEpoch());
      nonces.remove(0L);
      LedgerStage.drivePerasLiveTick(session, tracker, 50L, -1L, lastPruned, epochs, null);
      assertEquals(
          1L,
          session.resolver().snapshot().curr().orElseThrow().epoch(),
          "rollback re-provision defers while epoch 0 nonce is unpublished");
      nonces.put(0L, hash32(0x0A));
      LedgerStage.drivePerasLiveTick(session, tracker, 50L, -1L, lastPruned, epochs, null);
      assertEquals(
          0L,
          session.resolver().snapshot().curr().orElseThrow().epoch(),
          "resolver converges back to the rolled-back epoch 0");
    } finally {
      session.close();
    }
  }

  // ---- R3 L-1/L-2: live-clock thread registration + slot-length/metrics round advance ----------

  @Test
  void r3SessionCloseInterruptsLiveClockThread(@TempDir Path dir) throws Exception {
    var session =
        PerasDiffusionWiring.openSession(
            dir, new PerasEpochContextResolver(), PARAMS);
    Thread clock =
        Thread.ofPlatform()
            .daemon(true)
            .name("peras-live-clock")
            .start(
                () -> {
                  try {
                    Thread.sleep(60_000L);
                  } catch (InterruptedException interrupted) {
                    // expected: Session.close() interrupts the registered thread
                  }
                });
    session.registerLiveClockThread(clock);
    assertEquals(clock, session.liveClockThread());
    session.close();
    clock.join(2_000L);
    assertFalse(clock.isAlive(), "close() interrupts the live-clock thread immediately");
  }

  @Test
  void r3AdvanceVoteRoundForSlotGuardsNegativeAndHonorsSlotLength(@TempDir Path dir)
      throws Exception {
    var session =
        PerasDiffusionWiring.openSession(
            dir, new PerasEpochContextResolver(), PARAMS);
    try {
      assertEquals(1000L, session.slotLengthMillis(), "default slot length is 1s");
      session.setSlotLengthMillis(2000L);
      // 540s of chain time at 2s slots = slot 270 → round 270/90 = 3 under PARAMS.
      session.setArrivalRelativeNanos(() -> 540_000_000_000L);
      session.advanceVoteRoundFromClock();
      assertEquals(new PerasRoundNo(3), session.voteStore().currentRound());
      assertEquals(
          new PerasRoundNo(3), session.metrics().currentRound(), "metrics track the round");
      // A negative slot sentinel is a no-op, never an unsigned jump to ~2^63/90.
      session.advanceVoteRoundForSlot(-1L);
      assertEquals(new PerasRoundNo(3), session.voteStore().currentRound());
      assertEquals(new PerasRoundNo(3), session.metrics().currentRound());
    } finally {
      session.close();
    }
  }

  // ---- NEW L-1: bounded 4-entry slot latch
  // -------------------------------------------------------

  @Test
  void l1SlotLatchRetainsFourSlots() {
    var holder = new AtomicReference<>(syntheticCert(1));
    java.util.function.Supplier<Optional<PerasCert>> supplier = () -> Optional.of(holder.get());
    try {
      var first = ProducerWiring.pinnedPerasCertForSlot(100L, supplier);
      holder.set(syntheticCert(2));
      var second = ProducerWiring.pinnedPerasCertForSlot(101L, supplier);
      assertEquals("1", first.orElseThrow().roundNo().unsignedValue());
      assertEquals("2", second.orElseThrow().roundNo().unsignedValue());
      // Single-entry latch would have evicted slot 100; the 4-entry cache still pins it.
      holder.set(syntheticCert(3));
      var again = ProducerWiring.pinnedPerasCertForSlot(100L, supplier);
      assertEquals("1", again.orElseThrow().roundNo().unsignedValue(), "slot 100 still pinned");
    } finally {
      ProducerWiring.clearPerasSlotLatch();
    }
  }
}
