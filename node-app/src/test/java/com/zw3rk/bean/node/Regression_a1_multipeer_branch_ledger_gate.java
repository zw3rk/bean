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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for finding <b>A1</b> (Critical) of the 2026-09-08 adversarial review, pinned at the
 * <b>commit seam</b>: {@link ChainDbReorgExecutor} must consult a ledger gate immediately before
 * canonical publication, and a refused candidate must leave ChainDb and every derived sink
 * completely untouched.
 *
 * <p><b>What A1 was.</b> {@code FullNodeMain} configured a {@link BlockValidator} and passed it
 * only to the single-peer follow, where it enforces. {@code followMultiPeer} received no validator
 * at all, and the branch builder's identity / body-commitment / size / wire checks establish
 * neither transaction authorization nor value conservation. A candidate that passed those and broke
 * a ledger rule reached {@code ReorgCoordinator.reorg} and mutated canonical state unchecked.
 *
 * <p><b>The property pinned here</b> is the one that matters for safety and is independent of how
 * clever the ledger judgement itself is: <em>whatever</em> the gate decides to refuse is not
 * adopted, and refusing costs the chain nothing. The ledger judgement proper is pinned separately
 * in {@link Regression_a1_branch_ledger_threading}, and the gate's own policy (forward-extension
 * only, monitor vs enforce) in {@link Regression_a1_branch_gate_policy}.
 */
final class Regression_a1_multipeer_branch_ledger_gate {

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static BlockHeader forkHeader(int n, int variant, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        n,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        1L,
        hashV(n, variant));
  }

  /** Records every ledger point the reorg applied, so "no derived-sink mutation" is checkable. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    final List<Long> rolledBackTo = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rolledBackTo.add(point.slot());
    }
  }

  /** Builds a fork block per header with a trivial body — bodies are not what this test judges. */
  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          out.add(
              new ReorgCoordinator.ForkBlock(
                  new ChainDb.Block(
                      h.blockNo(),
                      h.slot(),
                      h.headerHash(),
                      h.prevHash(),
                      h.rawHeader(),
                      new byte[] {1}),
                  new LedgerPoint(h.slot(), h.headerHash()),
                  new byte[] {1}));
        }
        return Optional.of(out);
      };

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  /** A gate that always answers the same way — the executor's contract, isolated from policy. */
  private record FixedGate(ChainDbReorgExecutor.BranchLedgerValidator.Decision decision,
      boolean refuse)
      implements ChainDbReorgExecutor.BranchLedgerValidator {
    @Override
    public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      return new Verdict(decision, refuse, "fixture");
    }
  }

  /** Seeds a 0..3 chain into ChainDb and the sink, and returns it. */
  private static List<BlockHeader> seedChain(ChainDb db, RecordingSink sink) {
    List<BlockHeader> chain = new ArrayList<>();
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      BlockHeader h = forkHeader(n, 0, prev);
      chain.add(h);
      db.addBlock(
          new ChainDb.Block(
              h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), new byte[] {1}));
      sink.applyBlock(new LedgerPoint(h.slot(), h.headerHash()), new byte[0]);
      prev = h.headerHash();
    }
    return chain;
  }

  /** Our 0..3 chain extended by two more blocks — a forward extension. */
  private static List<BlockHeader> extendedBy(List<BlockHeader> chain, int howMany) {
    List<BlockHeader> extended = new ArrayList<>(chain);
    byte[] prev = chain.get(chain.size() - 1).headerHash();
    for (int n = chain.size(); n < chain.size() + howMany; n++) {
      BlockHeader h = forkHeader(n, 0, prev);
      extended.add(h);
      prev = h.headerHash();
    }
    return extended;
  }

  // ── The defect: a refused candidate must not be published ────────────────────────────────────

  @Test
  void aDivergentBranchIsNotAdoptedAndMutatesNothing(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);
      long tipBefore = db.tip().orElseThrow().blockNo();
      int appliedBefore = sink.applied.size();

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          new FixedGate(
              ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, /* refuse= */ true));

      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      assertEquals(
          ChainSelection.Outcome.REJECTED_INVALID,
          report.outcome(),
          "a ledger-divergent candidate must be refused, not adopted");
      assertEquals(
          tipBefore,
          db.tip().orElseThrow().blockNo(),
          "ChainDb must be byte-for-byte where it was: the refusal costs the chain nothing");
      assertEquals(
          appliedBefore, sink.applied.size(), "no derived sink saw the refused branch applied");
      assertTrue(sink.rolledBackTo.isEmpty(), "and nothing was rolled back on the way to refusing");
    }
  }

  @Test
  void anUnjudgeableBranchIsAlsoRefusedInEnforce(@TempDir java.nio.file.Path dir) {
    // Enforce must not adopt what it could not check. STATE_UNAVAILABLE is the honest answer for a
    // branch forking below our tip, whose ancestor state is not reconstructible.
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);
      long tipBefore = db.tip().orElseThrow().blockNo();

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          new FixedGate(
              ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
              /* refuse= */ true));

      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      // C5: not adopted, and reported as a hold (not a verdict on the branch), not as invalid.
      assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, report.outcome());
      assertEquals(tipBefore, db.tip().orElseThrow().blockNo(), "nothing adopted");
    }
  }

  // ── Controls: the gate must not break ordinary adoption ──────────────────────────────────────

  @Test
  void aValidBranchStillAdopts(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          new FixedGate(
              ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID, /* refuse= */ false));

      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertEquals(5, db.tip().orElseThrow().blockNo(), "the valid extension was adopted");
    }
  }

  @Test
  void monitorModeReportsButStillAdopts(@TempDir java.nio.file.Path dir) {
    // Persist-only. This is explicitly NOT a claim the branch was validated — it is the posture
    // that lets the gate be observed on live followers before it is allowed to reject anything.
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          new FixedGate(
              ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, /* refuse= */ false));

      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          report.outcome(),
          "monitor observes the divergence and adopts anyway");
      assertEquals(5, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void withNoGateInstalledBehaviourIsExactlyAsBefore(@TempDir java.nio.file.Path dir) {
    // Every local/replay caller that constructs an executor without a validator must be unchanged.
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);

      ChainDbReorgExecutor.ExecReport report =
          executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome());
      assertEquals(5, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void theGateSeesTheOrderedBranchAndWhetherItIsAForwardExtension(
      @TempDir java.nio.file.Path dir) {
    // The gate's two inputs must both be right: the ordered fork blocks, and the forward-extend
    // flag it uses to decide whether live state is the ancestor state at all.
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);
      List<Boolean> forwardSeen = new ArrayList<>();
      List<Integer> sizesSeen = new ArrayList<>();
      List<Long> firstSlotSeen = new ArrayList<>();

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          (forwardExtend, branch) -> {
            forwardSeen.add(forwardExtend);
            sizesSeen.add(branch.size());
            firstSlotSeen.add(branch.get(0).point().slot());
            return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
          });

      executor.executeReport(chain.get(0).headerHash(), extendedBy(chain, 2));

      assertEquals(List.of(true), forwardSeen, "extending our own tip is a forward extension");
      assertEquals(List.of(2), sizesSeen, "the gate sees exactly the two new blocks");
      assertEquals(List.of(4L), firstSlotSeen, "oldest first");
    }
  }

  @Test
  void aCompetingOlderAncestorIsNotReportedAsAForwardExtension(@TempDir java.nio.file.Path dir) {
    // The case the gate must refuse to judge against live state: a branch that forks BELOW our tip.
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = seedChain(db, sink);
      List<Boolean> forwardSeen = new ArrayList<>();

      // Fork from block 1 with a different variant, then extend past our tip so it is preferred.
      List<BlockHeader> competing = new ArrayList<>(chain.subList(0, 2));
      byte[] prev = chain.get(1).headerHash();
      for (int n = 2; n <= 6; n++) {
        BlockHeader h = forkHeader(n, 1, prev);
        competing.add(h);
        prev = h.headerHash();
      }

      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(
          (forwardExtend, branch) -> {
            forwardSeen.add(forwardExtend);
            return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
          });

      executor.executeReport(chain.get(0).headerHash(), competing);

      assertFalse(forwardSeen.isEmpty(), "the gate was consulted for the competing branch");
      assertFalse(
          forwardSeen.get(0),
          "a branch forking below our tip must NOT be presented as a forward extension — its "
              + "ancestor state is not the live view");
    }
  }
}
