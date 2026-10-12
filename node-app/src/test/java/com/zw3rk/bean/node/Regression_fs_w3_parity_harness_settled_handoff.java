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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.bench.CatchUpParityRun;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Driver;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Outcome;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Plan;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Stop;
import com.zw3rk.bean.node.bench.StateDigest;
import com.zw3rk.bean.node.sync.SettledCatchUpBoot;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream FS-W4b: after the settled catch-up stage a node has the settled files of a node that
 * caught up conventionally (the gap of {@code reports/fs-parity-settled-checkpoint.md}).
 *
 * <p>The stage's handoff writes the Praos nonce checkpoint at the handoff block H, which is k
 * blocks above the settled tip. A settled nonce checkpointer seeded from that file stood still
 * until the chain had grown k blocks past H, and the settled ledger checkpointer writes only when
 * the nonce file names its own settled point. So a node wrote no settled nonce checkpoint, no
 * ledger checkpoint and no pulser sidecar for k blocks after a stage, about twelve hours of mainnet
 * chain, where a conventional catch-up to the same tip has all three.
 *
 * <p>Every run here boots the PRODUCTION composition over a synthesized preview snapshot (k = 432)
 * and a hand-built chain of {@value #BLOCKS} blocks, with the settled digest on and the stage's
 * REAL handoff writer ({@link TurboResidueNonceCheckpoint#writeAtHandoff}, seeded as {@link
 * SettledCatchUpWiring#multiPeer} seeds it). The fixture headers carry no real signatures, so the
 * comparison of the writer with a validating validator is not part of these runs; the real-data
 * gate ({@code make catch-up-parity}) has it.
 */
final class Regression_fs_w3_parity_harness_settled_handoff {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /** Longer than k (preview: 432), so a settled tip exists at the handoff block. */
  private static final int BLOCKS = 520;

  /** A short tail: every digest point lies inside the k blocks after the handoff. */
  private static final int TAIL = 40;

  /** Deeper than the tail, so the rollback reaches into the span the stage stored. */
  private static final int ROLLBACK = 60;

  private String savedMode;

  @BeforeEach
  void checkpointModeOn() {
    savedMode = System.getProperty("cardano.bean.ledger.checkpoint");
    System.setProperty("cardano.bean.ledger.checkpoint", "true");
  }

  @AfterEach
  void restoreCheckpointMode() {
    if (savedMode == null) {
      System.clearProperty("cardano.bean.ledger.checkpoint");
    } else {
      System.setProperty("cardano.bean.ledger.checkpoint", savedMode);
    }
  }

  /**
   * One node: its boots, and the handoff writer of the stage over the composition of the latest
   * boot. The writer's seed is taken when the node boots, before the stage stores a block, as
   * {@link SettledCatchUpWiring#multiPeer} takes it.
   */
  private static final class Node implements Supplier<CatchUpParityComposition> {
    private final Supplier<CatchUpParityComposition> boot;
    private final byte[] snapshotState;
    private CatchUpParityComposition comp;
    private MultiPeerFollowBoot.SnapshotSeed seed;

    Node(Path dir) throws IOException {
      this.boot = ParityFixtures.boot(dir);
      this.snapshotState = Files.readAllBytes(dir.resolve("snap").resolve("state"));
    }

    @Override
    public CatchUpParityComposition get() {
      comp = boot.get();
      seed =
          MultiPeerFollowBoot.snapshotSeed(
              snapshotState, comp.snapshotPoint(), comp.chainDb(), comp.dbDir());
      return comp;
    }

    SettledCatchUpBoot.Handoff handoff() {
      return tip ->
          TurboResidueNonceCheckpoint.writeAtHandoff(
                  comp.chainDb(),
                  seed.nonces(),
                  seed.epoch(),
                  seed.ocert(),
                  seed.seedPoint() != null ? seed.seedPoint().hash() : comp.snapshotPoint().hash(),
                  seed.seedBlockNo(),
                  PREVIEW,
                  comp.praos().randomnessStabilisationWindow(),
                  PraosNonceCheckpoint.defaultPath(comp.dbDir()))
              .isPresent();
    }
  }

  private static List<byte[]> chain() {
    return ParityFixtures.chain(BLOCKS, Set.of(), 100);
  }

  private static Outcome run(Path dir, String name, Plan plan) throws Exception {
    Node node = new Node(Files.createDirectories(dir.resolve(name)));
    return CatchUpParityRun.run(
        node,
        chain(),
        plan,
        PREVIEW,
        (comp, sink) -> new SettledCatchUpStore.Checks(null, null, null, comp.applier(sink)),
        node.handoff());
  }

  private static Plan plan(Driver driver) {
    return Plan.of(driver, false, TAIL, ROLLBACK).withSettledDigest(true);
  }

  // ── gate (a): the stage with a real handoff equals the conventional catch-up, settled items too
  // ──

  @Test
  void theStageWithARealHandoffLeavesTheSettledFilesOfAConventionalCatchUp(@TempDir Path dir)
      throws Exception {
    Outcome conventional = run(dir, "a", plan(Driver.CONVENTIONAL));
    Outcome stage = run(dir, "b", plan(Driver.STAGE));

    // The whole gate: every compared item, and the stage's handoff checkpoint at H.
    assertEquals(List.of(), StateDigest.gate(conventional.digest(), stage.digest()));

    Map<String, String> a = conventional.digest().items();
    Map<String, String> b = stage.digest().items();
    // Not equal because absent: the handoff file was written at H, and both sides wrote the settled
    // checkpoint at every point where the settled tip had moved.
    assertEquals("true", b.get("run.handoffWritten"), b.toString());
    assertEquals(b.get("H.chain.tip").split(":")[0], b.get("H.file.nonce.point").split(":")[0]);
    for (String label : List.of("H", "adopt", "end")) {
      assertEquals("true", a.get(label + ".settled.written"), "conventional at " + label);
      assertEquals("true", b.get(label + ".settled.written"), "stage at " + label);
      assertEquals(64, b.get(label + ".settled.sigma.sha256").length(), label);
      assertEquals(64, b.get(label + ".settled.gov.sha256").length(), label);
    }
    // After the first settled step the one nonce file names the settled point on both sides, and it
    // is the point the ledger checkpoint was written at: k blocks below H, not H.
    assertEquals(a.get("H.settled.point"), a.get("adopt.file.nonce.point"));
    assertEquals(b.get("H.settled.point"), b.get("adopt.file.nonce.point"));
    assertNotEquals(b.get("H.file.nonce.point"), b.get("adopt.file.nonce.point"));
    // A rollback of fewer than k blocks does not move the settled tip: the bundle of `end` stays.
    assertEquals(b.get("end.settled.point"), b.get("rollback.settled.point"));
  }

  // ── gate (b): a stop at the handoff, and one a few blocks into the follow ──

  /** The stage driver, stopped as {@code stop} says, against the same driver uninterrupted. */
  private static Outcome[] stoppedAgainstUninterrupted(Path dir, Stop stop) throws Exception {
    Outcome whole = run(dir, "whole", plan(Driver.STAGE));
    Outcome stopped = run(dir, "stopped", plan(Driver.STAGE).withStop(stop));
    assertEquals(null, stopped.refusal(), stopped.digest().toString());
    // Every compared item at H, adopt, end and rollback, the settled items among them, and the
    // handoff checkpoint of the stopped run.
    assertEquals(List.of(), StateDigest.gate(whole.digest(), stopped.digest()));
    Map<String, String> items = stopped.digest().items();
    for (String label : List.of("H", "adopt", "end")) {
      assertEquals("true", items.get(label + ".settled.written"), "stopped run at " + label);
    }
    return new Outcome[] {whole, stopped};
  }

  /** The index the restarted node's chain store stood at, for the stop after {@code applied}. */
  private static int resumedAt(Outcome stopped, int applied) {
    return Integer.parseInt(stopped.digest().items().get("run.stop.resumedAt." + applied));
  }

  @Test
  void aCleanStopAtTheHandoffResumesToTheDigestsOfAnUninterruptedRun(@TempDir Path dir)
      throws Exception {
    // The one nonce file names H when the node stops: no settled checkpointer has run yet. The
    // restarted node has its whole chain (a clean stop keeps the volatile part), so the file is
    // honoured for the validators; the settled checkpointer must still write at the settled tip.
    Outcome[] runs = stoppedAgainstUninterrupted(dir, new Stop(true, 0, false));
    assertEquals(BLOCKS - TAIL, resumedAt(runs[1], BLOCKS - TAIL), "the restart stood at H");
    Map<String, String> items = runs[1].digest().items();
    assertEquals(
        items.get("H.chain.tip").split(":")[0],
        items.get("H.file.nonce.point").split(":")[0],
        "the file the restarted node read is the handoff checkpoint at H");
    assertEquals(items.get("H.settled.point"), items.get("adopt.file.nonce.point"));
  }

  @Test
  void aKillAtTheHandoffResumesToTheDigestsOfAnUninterruptedRun(@TempDir Path dir)
      throws Exception {
    // A kill loses the volatile part: the store comes back k blocks below H, and the nonce file,
    // which names H, is above the recovered tip. It is not honoured; the stage runs again from the
    // recovered tip and hands off again.
    Outcome[] runs = stoppedAgainstUninterrupted(dir, new Stop(true, 0, true));
    int h = BLOCKS - TAIL;
    assertEquals(h - 432, resumedAt(runs[1], h), "the store came back at its immutable tip");
    assertEquals("true", runs[1].digest().items().get("run.handoffWritten"));
  }

  @Test
  void aCleanStopAFewBlocksIntoTheFollowResumesToTheDigestsOfAnUninterruptedRun(@TempDir Path dir)
      throws Exception {
    // By now the settled checkpointer has replaced the handoff checkpoint: the file names a block
    // of the immutable store, and the restarted node seeds from it.
    Outcome[] runs = stoppedAgainstUninterrupted(dir, new Stop(false, 5, false));
    assertEquals(BLOCKS - TAIL + 5, resumedAt(runs[1], BLOCKS - TAIL + 5));
  }

  @Test
  void aKillAFewBlocksIntoTheFollowResumesToTheDigestsOfAnUninterruptedRun(@TempDir Path dir)
      throws Exception {
    Outcome[] runs = stoppedAgainstUninterrupted(dir, new Stop(false, 5, true));
    int applied = BLOCKS - TAIL + 5;
    int recovered = resumedAt(runs[1], applied);
    assertEquals(applied - 432, recovered, "the store came back at its immutable tip");
    assertTrue(recovered < BLOCKS - TAIL, "below H: the stage ran again and handed off again");
  }
}
