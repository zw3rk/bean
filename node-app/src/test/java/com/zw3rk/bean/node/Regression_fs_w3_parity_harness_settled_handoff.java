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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.bench.CatchUpParityRun;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Driver;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Outcome;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Plan;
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
}
