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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #178 (FG-1): the MONITOR {@code --forge-veto} gate must not do its per-forge
 * {@code System.err.printf} <b>inline on the forge critical path</b> — it is deferred to the async
 * telemetry drain, while the forge/skip verdict and the chosen tip stay byte-identical.
 *
 * <p><b>RCA.</b> The forge stage-detail CSV showed {@code forge_gate_ms} at 0.29–0.45 ms on
 * preview/preprod (both {@code --forge-veto monitor}) versus ~0.01 ms on leios ({@code
 * --abandon-equal-height-fork}, veto OFF). The {@code forge_gate} StageTiming stage in {@code
 * ForgeLoop.forgeSlot} is exactly {@code chainDb.tip()} + {@code forgeableGate.decide(slot, tip)},
 * run inside the {@code synchronized} forge block. On preview/preprod that gate is the MONITOR
 * vetoGate, whose sole per-forge cost was a synchronized, auto-flushed {@code System.err.printf}
 * (contended by ~40 forge/serve threads, redirected to a file) — the ~0.4 ms. It is <em>not</em> a
 * VRF prove (that is the earlier {@code vrf} stage, served from the #75/#82 leader-VRF cache) nor
 * the {@code preferCandidate} tiebreak (that is {@code mayForge}, upstream of {@code forgeSlot} and
 * outside every StageTiming bucket). Leios's gate does only a lock-free snapshot read here.
 *
 * <p><b>Fix.</b> {@link ProducerWiring#monitorForgeVetoVerdict} submits the ForgeAction compute +
 * the log write to the drain (like #164's 🎲 log and #141's ⚒️ log), and returns the byte-identical
 * {@code forgeOn(tip)}. This pins: (a) with a recording sink that never runs the task, nothing is
 * written to {@code System.err} during the call (the expensive write is off the forge path) yet the
 * verdict is already decided; and (b) the verdict (forge + chosen tip) is identical across the
 * recording sink, the deferred run, and the inline {@link ForgeTelemetrySink#DIRECT} default.
 *
 * <p>RED against an inline {@code System.err.printf} in the gate (the log lands during the call);
 * GREEN once the write is routed through the sink.
 */
final class Regression_178_forge_gate_monitor_log_off_critical_path {

  private static final long LEADER = 1_000L; // the led slot
  private static final long WALL = 1_000L; // wall-clock slot
  private static final long NOW = 5_000L; // wall-clock millis (== deadline in the monitor call)
  private static final long K = ForgeSyncGate.FORGE_MAX_SLOTS_BEHIND_WALLCLOCK; // 45
  private static final long NO_CANDIDATE = Long.MIN_VALUE; // no validated cross-peer candidate

  /** A {@link ForgeTelemetrySink} that captures submitted tasks WITHOUT running them. */
  private static final class RecordingSink implements ForgeTelemetrySink {
    final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void submit(Runnable task) {
      tasks.add(task); // deferred: never executed inline on the (forge) thread
    }
  }

  /** A tip at {@code slotNo}/{@code blockNo}; hash/header/body are irrelevant to the gate. */
  private static Optional<StoredBlock> tip(long blockNo, long slotNo) {
    return Optional.of(new StoredBlock(blockNo, slotNo, new byte[32], new byte[0], new byte[0]));
  }

  /** Run {@code body} with {@code System.err} captured, restoring it afterwards. */
  private static String captureErr(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setErr(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  // ── (a) the expensive write is OFF the forge path — deferred, never run inline ────────────────

  @Test
  void recordingSink_defersTheLog_nothingWrittenDuringTheCall() {
    RecordingSink sink = new RecordingSink();
    Optional<StoredBlock> tip = tip(500, 900); // 100 slots behind wall-clock (> K) ⇒ would SKIP
    List<ForgeLoop.Verdict> out = new ArrayList<>();
    String errDuringCall =
        captureErr(
            () ->
                out.add(
                    ProducerWiring.monitorForgeVetoVerdict(
                        LEADER,
                        tip,
                        WALL,
                        NOW,
                        K,
                        /* activeSlotsPerSecond= */ 0.05,
                        NO_CANDIDATE,
                        /* following= */ true,
                        // Height-only here: the tiebreak suppliers stay disarmed (this test pins
                        // the deferral, not the fork axis — covered by ForgeVetoStaleRuleTest).
                        () -> null,
                        () -> null,
                        false,
                        null,
                        sink)));

    // The synchronized System.err.printf did NOT run inline on the forge path — the whole point.
    assertEquals("", errDuringCall, "the monitor log must not be written inline in the gate");
    // Exactly one telemetry task was SUBMITTED (deferred), never dropped — a call-count assertion
    // that the forge_gate work moved to the drain.
    assertEquals(1, sink.tasks.size(), "exactly one deferred telemetry task submitted");

    // The verdict is already decided (byte-identical forgeOn(tip)) without the write.
    ForgeLoop.Verdict v = out.get(0);
    assertTrue(v.forge(), "monitor never blocks — always forges on the tip");
    assertSame(tip, v.tip(), "the chosen tip is the exact tip the gate was handed");

    // Running the deferred task NOW lands the same log line (deferred, not dropped) — and it
    // carries
    // the real decision (a stale tip ⇒ would SKIP).
    String deferred = captureErr(() -> sink.tasks.get(0).run());
    assertTrue(
        deferred.contains("[forge-veto monitor]"), "the deferred task writes the monitor log");
    assertTrue(deferred.contains("leader slot " + LEADER), "the log names the led slot");
    assertTrue(deferred.contains("would SKIP"), "the deferred log reflects the real ForgeAction");
    assertTrue(deferred.contains("forging anyway"), "monitor forges regardless (de-risk deploy)");
  }

  // ── (b) the verdict is byte-identical to the pre-fix inline gate, across sinks + tip states ───

  @Test
  void verdictIsForgeOnTip_regardlessOfSinkOrTipStaleness() {
    List<Optional<StoredBlock>> tips =
        List.of(
            tip(501, 999), // fresh: 1 slot behind ⇒ would FORGE
            tip(500, 900), // stale: 100 slots behind ⇒ would SKIP
            Optional.empty()); // no tip ⇒ would SKIP
    for (Optional<StoredBlock> tip : tips) {
      RecordingSink recording = new RecordingSink();
      // The recording sink never runs the task, so no inline write; DIRECT runs it inline.
      ForgeLoop.Verdict viaSink =
          ProducerWiring.monitorForgeVetoVerdict(
              LEADER, tip, WALL, NOW, K, /* activeSlotsPerSecond= */ 0.05, NO_CANDIDATE, true,
              () -> null, () -> null, false, null, recording);
      ForgeLoop.Verdict viaDirect =
          captureErrVerdict(
              () ->
                  ProducerWiring.monitorForgeVetoVerdict(
                      LEADER,
                      tip,
                      WALL,
                      NOW,
                      K,
                      /* activeSlotsPerSecond= */ 0.05,
                      NO_CANDIDATE,
                      true,
                      () -> null,
                      () -> null,
                      false,
                      null,
                      ForgeTelemetrySink.DIRECT));

      // The decision does not depend on the sink: always forge, always on the handed tip.
      assertTrue(viaSink.forge(), "monitor forges (recording sink)");
      assertTrue(viaDirect.forge(), "monitor forges (DIRECT sink)");
      assertSame(tip, viaSink.tip(), "recording-sink verdict keeps the exact tip");
      assertSame(tip, viaDirect.tip(), "DIRECT verdict keeps the exact tip");
    }
  }

  @Test
  void directSink_preservesTheInlineWrite_forUnwiredPaths() {
    // The un-wired default (tests / sole-producer) keeps the exact inline behaviour: DIRECT runs
    // the
    // task on the calling thread, so the log lands immediately, and the fresh-tip decision is
    // FORGE.
    Optional<StoredBlock> tip = tip(501, 999);
    List<ForgeLoop.Verdict> out = new ArrayList<>();
    String err =
        captureErr(
            () ->
                out.add(
                    ProducerWiring.monitorForgeVetoVerdict(
                        LEADER,
                        tip,
                        WALL,
                        NOW,
                        K,
                        /* activeSlotsPerSecond= */ 0.05,
                        NO_CANDIDATE,
                        true,
                        () -> null,
                        () -> null,
                        false,
                        null,
                        ForgeTelemetrySink.DIRECT)));
    assertTrue(err.contains("[forge-veto monitor]"), "DIRECT writes inline (un-wired default)");
    assertTrue(err.contains("would FORGE"), "a fresh tip logs a FORGE decision");
    assertFalse(out.isEmpty());
    assertTrue(out.get(0).forge(), "the verdict is still forgeOn(tip)");
    assertSame(tip, out.get(0).tip());
  }

  /** As {@link #captureErr} but returns the verdict the body produced (discarding stderr). */
  private static ForgeLoop.Verdict captureErrVerdict(
      java.util.function.Supplier<ForgeLoop.Verdict> body) {
    List<ForgeLoop.Verdict> out = new ArrayList<>();
    captureErr(() -> out.add(body.get()));
    return out.get(0);
  }

  @Test
  void atomicSnapshotReadOnce_deferredTaskHasNoTornPairAndNoNpe() {
    // BLOCKER-3: monitorForgeVetoVerdict reads ONE ForgeGateSnapshot in the deferred task. The
    // supplier returns a weighted snapshot first and null afterwards — the old double-get
    // (null-check then dereference for peer_ahead_blocks) NPE'd on exactly this sequence, and a
    // torn read would pair the best candidate with different boosts. Pin: one read, no NPE,
    // weighted-ahead computed from the single captured snapshot.
    Optional<StoredBlock> tip = tip(500, 900);
    byte[] tipHash = tip.orElseThrow().hash(); // all-zero, per tip() above
    SelectView ours = new SelectView(500, 900, new byte[28], 0, new byte[64]);
    SelectView cand = new SelectView(501, 901, new byte[28], 0, new byte[64]);
    ForgeSyncGate.ForgeGateSnapshot snap =
        new ForgeSyncGate.ForgeGateSnapshot(
            new ForgeSyncGate.BestCandidateTip(cand, new byte[32]),
            new ForgeSyncGate.WeightedBoosts(0L, 5L, true, tipHash),
            tipHash);
    AtomicInteger reads = new AtomicInteger();
    java.util.function.Supplier<ForgeSyncGate.ForgeGateSnapshot> supplier =
        () -> reads.incrementAndGet() == 1 ? snap : null;
    List<ForgeLoop.Verdict> out = new ArrayList<>();
    String err =
        captureErr(
            () ->
                out.add(
                    ProducerWiring.monitorForgeVetoVerdict(
                        LEADER,
                        tip,
                        WALL,
                        NOW,
                        K,
                        /* activeSlotsPerSecond= */ 0.05,
                        /* bestCandidateBlockNo= */ 501,
                        /* following= */ true,
                        () -> ours,
                        supplier,
                        true,
                        ChainOrder.conway(),
                        ForgeTelemetrySink.DIRECT)));
    assertEquals(1, reads.get(), "exactly one atomic snapshot read in the deferred task");
    assertTrue(
        err.contains("peer_tip_ahead=true"),
        "weighted-ahead from the single snapshot: cand 501+5 > ours 500+0 — log: " + err);
    assertTrue(err.contains("peer_ahead_blocks=6"), "weighted distance 506-500=6 — log: " + err);
    assertFalse(out.isEmpty());
    assertTrue(out.get(0).forge(), "monitor still never blocks");
  }
}
