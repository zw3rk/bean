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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Neon#xhigh regressions at the real {@link MultiPeerFollower} seam: HIGH-2 condition wakeup
 * (generation bump incl. prune-to-empty, never a ticker interrupt), HIGH-3 fail-closed commit
 * re-check, HIGH-4 fail-closed trusted-seed redirect, CRITICAL-5 atomic forge snapshot publication,
 * MEDIUM-1 weighted peer-ahead cache, and the CRITICAL-4 fragment-view invariant.
 */
final class PerasNeonRegressionTest {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    byte[] bare =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot)
            .writeEncoded(
                prevHash.length == 0
                    ? new byte[] {(byte) 0xf6}
                    : new CborWriter().writeBytes(prevHash).toByteArray())
            .writeBytes(ISSUER)
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, vrf))
            .writeBytes(filled(80, 0x44))
            .writeUInt(1)
            .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static ChainDb seedChain(Path dir, int tip) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= tip; n++) {
      byte[] ns8 = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(ns8));
      prev = BlockHeader.decode(ns8).headerHash();
    }
    return db;
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> {
          throw new UnsupportedOperationException("no peer is dialled by this test");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().build());
  }

  private static void await(BooleanSupplier cond, long millis, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + millis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within " + millis + " ms: " + what);
      }
      Thread.sleep(10);
    }
  }

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  @Test
  void wakeGenerationBumpsOnCertAndOnPruneToEmpty(@TempDir Path dir) {
    try (ChainDb db = seedChain(dir, 2)) {
      MultiPeerFollower f = follower(db);
      AtomicReference<PerasWeightSnapshot> live = new AtomicReference<>(PerasWeightSnapshot.EMPTY);
      f.perasWeightSnapshots(live::get);
      long gen0 = f.perasWakeGen();
      f.onPerasWeightSnapshotChanged(); // unchanged EMPTY fingerprint: no bump
      assertEquals(gen0, f.perasWakeGen());
      live.set(PerasWeightSnapshot.EMPTY.add(100L, hash32(7), 5L));
      f.onPerasWeightSnapshotChanged();
      assertEquals(gen0 + 1, f.perasWakeGen(), "cert arrival bumps the wake generation");
      f.onPerasWeightSnapshotChanged(); // same fingerprint: no bump
      assertEquals(gen0 + 1, f.perasWakeGen());
      live.set(PerasWeightSnapshot.EMPTY); // prune-to-empty must still wake (HIGH-2)
      f.onPerasWeightSnapshotChanged();
      assertEquals(gen0 + 2, f.perasWakeGen(), "prune-to-empty wakes immediately");
    }
  }

  @Test
  @Timeout(30)
  void certWakeDoesNotInterruptTheTickerThread(@TempDir Path dir) throws Exception {
    try (ChainDb db = seedChain(dir, 2)) {
      MultiPeerFollower f = follower(db);
      AtomicReference<PerasWeightSnapshot> live = new AtomicReference<>(PerasWeightSnapshot.EMPTY);
      f.perasWeightSnapshots(live::get);
      AtomicBoolean running = new AtomicBoolean(true);
      Thread ticker = f.startSelectionTicker(running::get);
      try {
        await(() -> f.selectionTickCount() >= 2, 5_000, "ticker ticks");
        long strayBefore = StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME);
        long ticksBefore = f.selectionTickCount();
        live.set(PerasWeightSnapshot.EMPTY.add(100L, hash32(9), 3L));
        f.onPerasWeightSnapshotChanged(); // must signal the condition, never interrupt
        await(() -> f.selectionTickCount() > ticksBefore, 5_000, "ticker re-evaluates after cert");
        assertTrue(ticker.isAlive());
        assertEquals(
            strayBefore,
            StrayInterrupt.count(MultiPeerFollower.SELECT_TICKER_NAME),
            "no stray-interrupt telemetry from a Peras wakeup");
      } finally {
        running.set(false);
        ticker.interrupt();
        ticker.join(5_000);
      }
    }
  }

  @Test
  void selectTickWithNoPeersPublishesAtomicSnapshotAndClearsWeightedAhead(@TempDir Path dir) {
    try (ChainDb db = seedChain(dir, 2)) {
      MultiPeerFollower f = follower(db);
      f.perasWeightSnapshots(() -> PerasWeightSnapshot.EMPTY);
      f.selectAndMaybeSwitch();
      assertEquals(null, f.forgeGateSnapshot().best(), "no candidate: forge gate fails open");
      assertEquals(ForgeSyncGate.WeightedBoosts.INACTIVE, f.weightedBoosts());
      assertFalse(f.weightedPeerAhead(), "no peers: nobody is weighted-ahead (MEDIUM-1)");
      assertEquals(null, f.bestCandidateView());
    }
  }

  @Test
  void ourFragmentViewReachesTheSampledTip(@TempDir Path dir) throws Exception {
    try (ChainDb db = seedChain(dir, 3)) {
      MultiPeerFollower f = follower(db);
      Method m = MultiPeerFollower.class.getDeclaredMethod("ourFragmentView");
      m.setAccessible(true);
      @SuppressWarnings("unchecked")
      Optional<AnchoredFragmentView> view = (Optional<AnchoredFragmentView>) m.invoke(f);
      assertTrue(view.isPresent(), "our fragment view builds against the live chain");
      long tipNo = db.tip().orElseThrow().blockNo();
      assertEquals(
          tipNo, view.orElseThrow().points().get(view.orElseThrow().points().size() - 1).blockNo());
      assertEquals(tipNo, view.orElseThrow().tipView().orElseThrow().blockNo());
    }
  }

  @Test
  void stillPreferredAtCommitFailsClosedWhenCandidateViewUnavailable(@TempDir Path dir)
      throws Exception {
    try (ChainDb db = seedChain(dir, 2)) {
      MultiPeerFollower f = follower(db);
      // Non-empty snapshot + a ghost peer (no fragment): legacy would adopt the far longer
      // candidateTip by raw height; weighted must fail closed (HIGH-3).
      f.perasWeightSnapshots(() -> PerasWeightSnapshot.EMPTY.add(100L, hash32(3), 5L));
      Method m =
          MultiPeerFollower.class.getDeclaredMethod(
              "stillPreferredAtCommit", String.class, SelectView.class);
      m.setAccessible(true);
      SelectView farFuture = new SelectView(999, 9999, new byte[28], 0, new byte[64]);
      assertEquals(false, m.invoke(f, "ghost-peer", farFuture));
    }
  }

  @Test
  void gateTrustedRedirectFailsClosedOnDisjointOrMissingViews() throws Exception {
    Method m =
        MultiPeerFollower.class.getDeclaredMethod(
            "gateTrustedRedirect",
            String.class,
            String.class,
            PerasWeightSnapshot.class,
            Map.class);
    m.setAccessible(true);
    FragmentPoint anchor = new FragmentPoint(100, hash32(21), 100);
    FragmentPoint wTip = new FragmentPoint(101, hash32(22), 101);
    AnchoredFragmentView winner =
        AnchoredFragmentView.anchoredAt(
            anchor, List.of(wTip), new SelectView(101, 101, hash32(31), 0, hash32(32)));
    FragmentPoint foreignAnchor = new FragmentPoint(900, hash32(41), 900);
    FragmentPoint seedTip = new FragmentPoint(901, hash32(42), 901);
    AnchoredFragmentView seed =
        AnchoredFragmentView.anchoredAt(
            foreignAnchor, List.of(seedTip), new SelectView(901, 901, hash32(31), 0, hash32(32)));
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(wTip.slot(), wTip.hash(), 50L);
    // Disjoint seed view: never redirect onto the lighter untrusted-position seed (HIGH-4).
    assertEquals(
        "winner", m.invoke(null, "seed", "winner", snap, Map.of("winner", winner, "seed", seed)));
    // Missing seed view: fail closed to the winner.
    assertEquals("winner", m.invoke(null, "seed", "winner", snap, Map.of("winner", winner)));
    // Seed at least as heavy over a shared anchor: redirect approved.
    FragmentPoint s1 = new FragmentPoint(101, hash32(51), 101);
    FragmentPoint s2 = new FragmentPoint(102, hash32(52), 102);
    AnchoredFragmentView heavySeed =
        AnchoredFragmentView.anchoredAt(
            anchor, List.of(s1, s2), new SelectView(102, 102, hash32(31), 0, hash32(32)));
    PerasWeightSnapshot seedHeavySnap = PerasWeightSnapshot.EMPTY.add(s2.slot(), s2.hash(), 100L);
    assertEquals(
        "seed",
        m.invoke(
            null, "seed", "winner", seedHeavySnap, Map.of("winner", winner, "seed", heavySeed)));
  }

  private static Optional<AnchoredFragmentView> candidateView(MultiPeerFollower f, String peer)
      throws Exception {
    Method m = MultiPeerFollower.class.getDeclaredMethod("candidateFragmentView", String.class);
    m.setAccessible(true);
    @SuppressWarnings("unchecked")
    Optional<AnchoredFragmentView> view = (Optional<AnchoredFragmentView>) m.invoke(f, peer);
    return view;
  }

  @Test
  void competingFragmentsForeignAnchorRejectedNeverGenesis(@TempDir Path dir) throws Exception {
    // BLOCKER-1: on a young from-genesis chain, a peer fragment anchored at an UNKNOWN 32-byte
    // hash must be REJECTED (empty view) — never fabricated into a Genesis/Origin anchor that
    // falsely matches ours at genesis. Competing fragments on the SAME follower: the valid
    // stored-anchor peer and the true origin peer still build views; only the foreign one is
    // refused.
    try (ChainDb db = seedChain(dir, 2)) {
      MultiPeerFollower f = follower(db);
      byte[] block1Hash = db.atNumber(1L).orElseThrow().hash();

      // Valid competing fragment anchored at our stored block 1.
      CandidateFragment valid = new CandidateFragment(block1Hash, h -> true, 2160);
      valid.extend(BlockHeader.decode(hdr(2, 200L, block1Hash, 0x41)));
      f.registry().register("valid", valid);

      // Foreign fragment anchored at a 32-byte hash we have never stored.
      byte[] foreignAnchor = hash32(0x77);
      CandidateFragment foreign = new CandidateFragment(foreignAnchor, h -> true, 2160);
      foreign.extend(BlockHeader.decode(hdr(500, 50_000L, foreignAnchor, 0x40)));
      f.registry().register("foreign", foreign);

      // True genesis-anchored fragment (empty anchor hash) on this young chain.
      CandidateFragment origin = new CandidateFragment(new byte[0], h -> true, 2160);
      origin.extend(BlockHeader.decode(hdr(0, 0L, new byte[0], 0x40)));
      f.registry().register("origin", origin);

      assertTrue(candidateView(f, "valid").isPresent(), "stored-anchor fragment builds a view");
      assertTrue(
          candidateView(f, "valid").orElseThrow().anchor().isPresent(),
          "stored-anchor fragment carries its positioned anchor");
      assertTrue(
          candidateView(f, "foreign").isEmpty(),
          "unknown non-origin anchor hash is rejected, never treated as Genesis (BLOCKER-1)");
      var originView = candidateView(f, "origin");
      assertTrue(originView.isPresent(), "true origin anchor on a young chain still builds");
      assertTrue(
          originView.orElseThrow().anchor().isEmpty(),
          "origin anchor is the ONLY empty anchor the builder may produce here");
    }
  }
}
