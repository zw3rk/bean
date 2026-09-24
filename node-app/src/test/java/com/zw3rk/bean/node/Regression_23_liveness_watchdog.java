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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>liveness / self-inflicted-starvation</b> failure class (#23): a ~57 tx/s
 * flood froze a live leios producer's follow ~305 s while the log was wall-to-wall {@code [txsub]}
 * tx-diffusion (the RCA records no restart — #23's shed recovered it). NEITHER pre-existing
 * follow watchdog fired: the {@link FollowStallWatchdog} / partition watch key on delivery
 * droughts, and {@link AdoptStuckWatchdog} on peers-ahead-but-cannot-adopt. This was the missing
 * THIRD class — consensus starved by the node's own best-effort tx-serving.
 *
 * <p>The fix: a fifth, mempool-keyed watchdog ({@link LivenessWatchdog}) fires when the adopted tip
 * is frozen WHILE the node is busy (a non-empty mempool) for a sustained window. It raises a loud,
 * DISTINCT alarm, publishes a queryable gauge ({@link MultiPeerFollower#livenessState()}), and
 * SHEDS best-effort load — pausing outbound TxSubmission2 serving via the shared {@link
 * LivenessShedController} — until the tip advances, then resumes. Before the fix nothing consumed
 * those inputs; these tests drive the loop's {@link MultiPeerFollower#livenessTick} with a
 * synthetic clock (the exact pattern the adopt-stuck / partition regressions use).
 *
 * <p><b>2026-08-12: the incident's block evidence is now supplied explicitly.</b> {@code
 * livenessTick} no longer fires on the window alone — a bare timer crosses ~110×/day on ordinary
 * mainnet inter-block variance (see {@code Regression_23_liveness_requires_block_evidence}), so the
 * fire is gated on {@link MultiPeerFollower#livenessCorroborated}. These tests therefore pass
 * peer-height evidence ({@link #PEER_TIP} ahead of {@link #OUR_TIP}) so the shed/release state
 * machine is exercised. The assertions are unchanged; only the inputs are now stated rather than
 * assumed.
 *
 * <p><b>Correction (BEAN-ADR-20260817-08).</b> That evidence is <em>not</em> what the ~50 tx/s
 * incident had — its RCA records zero RollForwards on the 2 connected bearers, so no peer was ever
 * ahead by height. The incident's own coverage is pinned separately in {@code
 * Regression_ADR08_liveness_incident_shape_coverage}; these tests pin the peer-ahead arm.
 */
final class Regression_23_liveness_watchdog {

  // A short window for the tests: the timing decision is identical to the live 75 s window, just
  // crossed within one synthetic tick (mirrors the adopt-stuck / partition regressions' approach).
  private static final long TEST_WINDOW = 1_000;

  // A SUSTAINED peer-ahead shape: bean's tip frozen at OUR_TIP while peers advertise validated
  // chains 3 blocks beyond it — blocks that provably exist and that a starved node never adopted.
  //
  // NOT the recorded ~50 tx/s incident's evidence: that event had ZERO RollForwards on its 2 bearers
  // (lode/research/performance/follow-stall-under-diffusion-load.md §0), so every candidate fragment
  // froze with the tip and NO peer was ever ahead by height. These constants describe the shape the
  // peer-ahead ARM covers, not the shape of the incident — see
  // Regression_ADR08_liveness_incident_shape_coverage.
  private static final long OUR_TIP = 100L;
  private static final long PEER_TIP = 103L;

  /**
   * THE GAP (red before the fix): the adopted tip stays frozen while the mempool is non-empty
   * (busy) past the window. Before the fix nothing surfaced it and nothing shed the load. Now the
   * liveness alarm MUST fire, publish the stalled gauge, and ENGAGE the tx-diffusion shed.
   */
  @Test
  @Timeout(30)
  void tipFrozenWhileBusy_alarmFiresShedEngagedGaugePublished(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed);

    long frozenTv = db.tipVersion(); // the tip is not advancing across the ticks below
    LivenessWatchdog wd = new LivenessWatchdog(TEST_WINDOW, frozenTv, 0L);

    // Within the window, busy (mempool 42 tx) ⇒ building, no fire, nothing published, no shed.
    assertFalse(
        follower.livenessTick(wd, frozenTv, 42, OUR_TIP, PEER_TIP, TEST_WINDOW),
        "still within the sustained-stall window ⇒ no fire");
    assertNull(follower.livenessState(), "nothing published while the stall is still building");
    assertFalse(shed.shedding(), "diffusion still flowing while building");

    // Past the window, tip still frozen, mempool still non-empty ⇒ the liveness alarm FIRES.
    assertTrue(
        follower.livenessTick(wd, frozenTv, 42, OUR_TIP, PEER_TIP, TEST_WINDOW + 1),
        "tip frozen past the window while busy (42 tx) ⇒ LIVENESS fires");
    MultiPeerFollower.LivenessState s = follower.livenessState();
    assertNotNull(s, "the liveness gauge is published for external monitoring");
    assertTrue(s.stalled(), "gauge reads STALLED");
    assertTrue(s.shedding(), "gauge reports tx-diffusion is being shed");
    assertEquals(42, s.mempoolDepth(), "names the busy mempool depth");
    assertEquals(frozenTv, s.tipVersion(), "names the frozen tip version");
    // The SHED is engaged — every outbound MempoolTxProvider now announces nothing (paused).
    assertTrue(shed.shedding(), "the shared shed switch is engaged");
    assertEquals(1, shed.engagements(), "engaged exactly once");
    db.close();
  }

  /**
   * GUARDRAIL (reversibility): once consensus recovers — the tip advances — the shed is RELEASED
   * and diffusion resumes; the gauge flips to not-stalled. The shed can never become a permanent
   * throttle.
   */
  @Test
  @Timeout(30)
  void afterTipAdvances_shedReleasedAndDiffusionResumes(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(TEST_WINDOW, frozenTv, 0L);
    // BEAN-ADR-20260817-07: the live loop samples peer-ahead once per health tick and a lead counts
    // as evidence only once it has survived a full tick, so the stall is driven with the same
    // in-window-then-past-window pair the primary test above uses. No assertion below is changed.
    assertFalse(
        follower.livenessTick(wd, frozenTv, 10, OUR_TIP, PEER_TIP, TEST_WINDOW),
        "still within the window ⇒ no fire, but the lead is now established");
    assertTrue(
        follower.livenessTick(wd, frozenTv, 10, OUR_TIP, PEER_TIP, TEST_WINDOW + 1),
        "engage the shed on the stall");
    assertTrue(shed.shedding(), "shed engaged");

    // The tip advances (a fresh tipVersion) — consensus recovered. The shed must release.
    long advancedTv = frozenTv + 1;
    assertFalse(
        follower.livenessTick(wd, advancedTv, 10, OUR_TIP, PEER_TIP, TEST_WINDOW + 2),
        "tip advanced ⇒ not stalled this tick");
    assertFalse(shed.shedding(), "the shed is RELEASED once the tip advances — diffusion resumes");
    MultiPeerFollower.LivenessState s = follower.livenessState();
    assertNotNull(s);
    assertFalse(s.stalled(), "gauge flipped to not-stalled on recovery");
    assertFalse(s.shedding(), "gauge reports diffusion resumed");
    db.close();
  }

  /**
   * GUARDRAIL (healthy under load): while the adopted tip keeps advancing, a busy mempool never
   * trips the watchdog and never sheds — a producer forging under load is not stalled.
   */
  @Test
  @Timeout(30)
  void tipAdvancingUnderLoad_neverFiresNeverSheds(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed);

    long tv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(TEST_WINDOW, tv, 0L);
    // Each tick the tip advances (a new version) even though the mempool is busy the whole time and
    // the ticks are far apart (10× the window) — never a fire, never a shed.
    for (int i = 1; i <= 5; i++) {
      assertFalse(
          follower.livenessTick(wd, tv + i, 100, OUR_TIP, PEER_TIP, i * 10L * TEST_WINDOW),
          "tip advancing under load ⇒ no fire on tick " + i);
    }
    assertFalse(shed.shedding(), "a healthy-under-load producer is never shed");
    assertNull(follower.livenessState(), "no stalled gauge ever published under healthy load");
    db.close();
  }

  /**
   * GUARDRAIL (idle net; the classes never mask each other): a frozen tip on a QUIET net — empty
   * mempool, no diffusion load — is not a self-inflicted stall. That quiet-frozen case belongs to
   * the delivery-drought watchdogs (partition / follow-stall), so liveness stays silent and sheds
   * nothing, no matter how long the tip is frozen.
   */
  @Test
  @Timeout(30)
  void emptyMempoolFrozenTip_neverFires_deliveryDroughtOwnsIt(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    LivenessShedController shed = new LivenessShedController();
    MultiPeerFollower follower = follower(db, shed);

    long frozenTv = db.tipVersion();
    LivenessWatchdog wd = new LivenessWatchdog(TEST_WINDOW, frozenTv, 0L);
    // Tip frozen for ages but the mempool is empty (depth 0 ⇒ not busy) ⇒ never a self-inflicted
    // stall.
    assertFalse(
        follower.livenessTick(wd, frozenTv, 0, OUR_TIP, PEER_TIP, 100 * TEST_WINDOW),
        "frozen tip but idle (empty mempool) ⇒ liveness stays silent");
    assertNull(follower.livenessState(), "no liveness gauge on the quiet/idle shape");
    assertFalse(shed.shedding(), "nothing shed on a quiet net");
    db.close();
  }

  // ── harness (a minimal follower; livenessTick is driven directly, so follow()/runPeer are
  // unused)
  // ─────────

  private MultiPeerFollower follower(ChainDb db, LivenessShedController shed) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> {
          throw new UnsupportedOperationException("follow() is not exercised by these tests");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().livenessShed(shed).build());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
