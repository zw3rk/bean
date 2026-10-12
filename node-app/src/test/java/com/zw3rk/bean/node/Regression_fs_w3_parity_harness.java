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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.bench.CatchUpParityRun;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Driver;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Outcome;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Plan;
import com.zw3rk.bean.node.bench.StateDigest;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W3, the catch-up parity harness (plan section 5, review R4). Every run boots the
 * PRODUCTION composition over a synthesized snapshot ({@link CatchUpParityComposition}) and feeds
 * it a hand-built chain.
 *
 * <p>The first three tests show that the gate is not vacuous: it passes when it must, it notices a
 * changed ledger, and it fails on the retired residue path, which differs from the follower only
 * after the follower's next block.
 */
final class Regression_fs_w3_parity_harness {

  /** 40 blocks, 2,500 slots apart: crosses the freeze slot and the next epoch boundary. */
  private static final int BLOCKS = 40;

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  private static Outcome run(Path dir, List<byte[]> blocks, Plan plan) throws Exception {
    return CatchUpParityRun.run(ParityFixtures.boot(dir), blocks, plan, PREVIEW);
  }

  private static Outcome run(
      Path dir,
      List<byte[]> blocks,
      Plan plan,
      java.util.function.BiFunction<
              CatchUpParityComposition,
              com.zw3rk.bean.consensus.runtime.BlockSink,
              SettledCatchUpStore.Checks>
          checks)
      throws Exception {
    return CatchUpParityRun.run(ParityFixtures.boot(dir), blocks, plan, PREVIEW, checks);
  }

  private static Path sub(Path dir, String name) throws Exception {
    return Files.createDirectories(dir.resolve(name));
  }

  private static List<String> diff(Outcome a, Outcome b) {
    return StateDigest.diff(a.compared(), b.compared());
  }

  private static List<byte[]> chain() {
    return ParityFixtures.chain(BLOCKS, Set.of());
  }

  // ── the gate is not vacuous (1): two conventional runs agree, over real, non-trivial state ──

  @Test
  void twoConventionalRunsGiveEqualDigests(@TempDir Path dir) throws Exception {
    Plan plan = Plan.of(Driver.CONVENTIONAL, false, 10, 0);
    Outcome a = run(sub(dir, "a"), chain(), plan);
    Outcome b = run(sub(dir, "b"), chain(), plan);
    assertEquals(List.of(), diff(a, b), "two conventional runs of one chain must be equal");
    // Not equal because empty: the digest has the compared points and real state in them.
    Set<String> labels = new HashSet<>();
    a.compared().items().keySet().forEach(k -> labels.add(k.substring(0, k.indexOf('.'))));
    assertTrue(labels.containsAll(Set.of("H", "adopt", "end")), labels.toString());
    assertTrue(labels.stream().anyMatch(l -> l.startsWith("freeze")), "the freeze slot: " + labels);
    assertTrue(labels.stream().anyMatch(l -> l.startsWith("boundary")), "a boundary: " + labels);
    assertEquals("1", a.compared().items().get("end.utxo.count"), a.compared().toString());
    assertEquals("true", a.compared().items().get("end.forge.sigmaDependentStateReady"));
    assertTrue(
        a.compared().items().containsKey("end.pulser.freeze.sha256"),
        "the pulser freeze is part of the digest");
    assertNotEquals(
        a.compared().items().get("H.ledger.sigma.sha256"),
        a.compared().items().get("end.ledger.sigma.sha256"),
        "the stake state moves between H and the end");
  }

  // ── (2): a removed transaction changes the digest ──

  @Test
  void aRemovedTransactionChangesTheDigest(@TempDir Path dir) throws Exception {
    Plan plan = Plan.of(Driver.CONVENTIONAL, false, 10, 0);
    Outcome full = run(sub(dir, "a"), chain(), plan);
    Outcome removed = run(sub(dir, "b"), ParityFixtures.chain(BLOCKS, Set.of(35)), plan);
    List<String> diffs = diff(full, removed);
    assertFalse(diffs.isEmpty(), "dropping one spend must be seen");
    assertTrue(
        diffs.stream().anyMatch(d -> d.startsWith("end.utxo.")),
        "and seen in the UTxO items: " + diffs);
  }

  // ── (3): the retired residue path fails the gate ──

  @Test
  void theOldResiduePathFailsTheGate(@TempDir Path dir) throws Exception {
    Plan conventional = Plan.of(Driver.CONVENTIONAL, false, 10, 0);
    Plan residue = Plan.of(Driver.RESIDUE, false, 10, 0);
    Outcome expected = run(sub(dir, "a"), chain(), conventional);
    Outcome old = run(sub(dir, "b"), chain(), residue);
    List<String> diffs = diff(expected, old);
    System.out.println("residue path differs from the conventional catch-up in: " + diffs);
    assertFalse(diffs.isEmpty(), "the residue path advances the UTxO behind the composed sink");
    // The defect shows up after the follower's next block (review R4): that is what the tail is
    // for.
    assertTrue(
        diffs.stream().anyMatch(d -> d.startsWith("adopt.") || d.startsWith("end.")),
        "the difference is visible after the first adoption: " + diffs);
  }

  // ── the stage equals the conventional catch-up, through the tail and a rollback ──

  @Test
  void theStageEqualsTheConventionalCatchUpThroughTheTailAndARollback(@TempDir Path dir)
      throws Exception {
    // Roll back 14 blocks: 4 more than the tail, so the rollback reaches into the stage's span.
    Outcome conventional = run(sub(dir, "a"), chain(), Plan.of(Driver.CONVENTIONAL, false, 10, 14));
    Outcome stage = run(sub(dir, "b"), chain(), Plan.of(Driver.STAGE, false, 10, 14));
    assertEquals(List.of(), diff(conventional, stage));
    assertTrue(stage.compared().items().containsKey("rollback.utxo.touched.sha256"));
    assertEquals(BLOCKS - 10, stage.stored(), "the stage stored the settled span");
    assertEquals(null, stage.refusal());
  }

  @Test
  void theStageEqualsTheConventionalCatchUpAfterARestart(@TempDir Path dir) throws Exception {
    Outcome conventional = run(sub(dir, "a"), chain(), Plan.of(Driver.CONVENTIONAL, false, 10, 0));
    Outcome stage =
        run(sub(dir, "b"), chain(), Plan.of(Driver.STAGE, false, 10, 0).withRestartAfter(12));
    assertEquals(List.of(), diff(conventional, stage));
  }

  // ── the settled ledger checkpoint and the pulser sidecar (R4, digest item 4) ──

  @Test
  void theSettledLedgerCheckpointIsEqualOverAChainLongerThanK(@TempDir Path dir) throws Exception {
    // The settled checkpoint sits at the tip minus k (preview: 432), so the chain must be longer
    // than k, and the tail deeper than k for the settled tip to be past the handoff block.
    List<byte[]> blocks = ParityFixtures.chain(520, Set.of(), 100);
    String saved = System.getProperty("cardano.bean.ledger.checkpoint");
    System.setProperty("cardano.bean.ledger.checkpoint", "true");
    try {
      Plan conventional = Plan.of(Driver.CONVENTIONAL, false, 480, 400).withSettledDigest(true);
      Plan stage = Plan.of(Driver.STAGE, false, 480, 400).withSettledDigest(true);
      Outcome a = run(sub(dir, "a"), blocks, conventional);
      Outcome b = run(sub(dir, "b"), blocks, stage);
      assertEquals(List.of(), diff(a, b));
      var items = b.compared().items();
      assertEquals("true", items.get("end.settled.written"), items.toString());
      assertTrue(
          items.get("end.settled.sigma.sha256").length() == 64, "the settled sigma is hashed");
      assertTrue(
          items.get("end.settled.gov.sha256").length() == 64, "the settled governance is hashed");
      assertTrue(items.containsKey("end.settled.pulser.sha256"));
    } finally {
      if (saved == null) {
        System.clearProperty("cardano.bean.ledger.checkpoint");
      } else {
        System.setProperty("cardano.bean.ledger.checkpoint", saved);
      }
    }
  }

  // ── fault variants: the stage stops before the bad block and equals the conventional state ──

  /**
   * A check set that refuses the blocks at the given indices of the input, as the follower would.
   */
  private static java.util.function.BiFunction<
          CatchUpParityComposition,
          com.zw3rk.bean.consensus.runtime.BlockSink,
          SettledCatchUpStore.Checks>
      refusing(List<byte[]> blocks, int badIndex, boolean body) {
    byte[] badHash =
        com.zw3rk.bean.node.sync.SyntheticConwayChain.hashOf(blocks.get(badIndex));
    return (comp, sink) ->
        new SettledCatchUpStore.Checks(
            body
                ? (raw, header) -> {
                  if (java.util.Arrays.equals(header.headerHash(), badHash)) {
                    throw new IllegalStateException("body does not match the header");
                  }
                }
                : null,
            body
                ? null
                : header -> {
                  if (java.util.Arrays.equals(header.headerHash(), badHash)) {
                    throw new IllegalStateException("bad KES signature");
                  }
                },
            null,
            comp.applier(sink));
  }

  @Test
  void aRefusedBodyStopsTheStageBeforeTheBlockAndEqualsTheConventionalPrefix(@TempDir Path dir)
      throws Exception {
    List<byte[]> blocks = chain();
    int bad = 20;
    // A batch is checked as a whole and stored as a whole (plan 3.3): batches of 7 put block 20 in
    // the third batch, so the stage keeps the two batches before it, blocks 0 to 13.
    Plan plan = Plan.of(Driver.STAGE, false, 10, 0).withBatch(7);
    Outcome stage = run(sub(dir, "b"), blocks, plan, refusing(blocks, bad, true));
    assertEquals(SettledCatchUpMetrics.Reason.BODY_REFUSED, stage.refusal());
    assertEquals(
        14, stage.stored(), "the batches before the bad one are stored, the bad one is not");
    Outcome expected =
        run(
            sub(dir, "a"),
            blocks,
            Plan.of(Driver.CONVENTIONAL, false, 0, 0).withLimit((int) stage.stored()));
    assertEquals(List.of(), diff(expected, stage));
  }

  @Test
  void aRefusedHeaderStopsTheStageBeforeTheBlockAndEqualsTheConventionalPrefix(@TempDir Path dir)
      throws Exception {
    List<byte[]> blocks = chain();
    Plan plan = Plan.of(Driver.STAGE, false, 10, 0).withBatch(7);
    Outcome stage = run(sub(dir, "b"), blocks, plan, refusing(blocks, 20, false));
    assertEquals(SettledCatchUpMetrics.Reason.HEADER_REFUSED, stage.refusal());
    assertEquals(14, stage.stored());
    Outcome expected =
        run(
            sub(dir, "a"),
            blocks,
            Plan.of(Driver.CONVENTIONAL, false, 0, 0).withLimit((int) stage.stored()));
    assertEquals(List.of(), diff(expected, stage));
  }
}
