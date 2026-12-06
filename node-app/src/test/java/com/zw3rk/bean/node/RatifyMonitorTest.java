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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.replay.GenesisStakingReplay;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * The recurring-RATIFY monitor (HE-B1). Verifies the monitor's mechanics — candidate computation
 * from live state and the once-per-boundary trigger — not the candidate's correctness against a
 * node, which is the oracle soak's job (the monitor is deliberately apply-free).
 */
final class RatifyMonitorTest {

  // A minimal served-pparams CBOR array: 13 entries, idx 12 = protocol version [10, 0].
  private static final byte[] PPARAMS = HexFormat.of().parseHex("8D000000000000000000000000820A00");

  private static LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, false),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static RatifyMonitor monitor(
      EpochSchedule epochs, long bootstrapEpoch, AtomicInteger fires) {
    return new RatifyMonitor(
        epochs,
        bootstrapEpoch,
        GovRelation.ROOT,
        () -> {
          fires.incrementAndGet();
          return GovState.EMPTY;
        },
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> PPARAMS,
        bestEffortInputs());
  }

  @Test
  void candidateForEmptyGovStateLeavesPparamsUnchanged() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    RatifyMonitor m = monitor(epochs, 1000, new AtomicInteger());
    RatifyLoop.Outcome outcome = m.candidateForEpoch(1001);
    assertArrayEquals(PPARAMS, outcome.pparams(), "no tabled proposals ⇒ no pparam change");
    assertTrue(outcome.enactedIds().isEmpty());
  }

  @Test
  void armedFromAGenesisStakingReplayProducesACandidate() {
    // The milestone's point: a RatifyMonitor wired to a from-genesis GenesisStakingReplay state
    // (no snapshot) computes a candidate. seedGenesis arms the pool distribution (snapshots != null,
    // the verified unblock); the gov/delegation/stake suppliers read the genesis-built state.
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, epochs);
    replay.seedGenesis();

    RatifyMonitor m =
        replay.ratifyMonitor(
            epochs, 0L, () -> PPARAMS, new CommitteeState(List.of(), Ratio.ZERO, false, false), 30L);

    RatifyLoop.Outcome outcome = m.candidateForEpoch(1);
    assertArrayEquals(PPARAMS, outcome.pparams(), "empty gov from genesis ⇒ no pparam change");
    assertTrue(outcome.enactedIds().isEmpty());
  }

  @Test
  void monitorsEachBoundaryExactlyOnceFromTheFirstEpoch() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    long bootstrap = 1000;
    AtomicInteger fires = new AtomicInteger();
    RatifyMonitor m = monitor(epochs, bootstrap, fires);

    // A block still in the bootstrap epoch: before the first monitored boundary → no fire.
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(bootstrap), new byte[32]), new byte[0]);
    assertEquals(0, fires.get());

    // Entering epoch 1001 (bootstrap + 1) → fires once.
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001), new byte[32]), new byte[0]);
    assertEquals(1, fires.get());

    // Another block in 1001 → no re-fire (idempotent per epoch).
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001) + 10, new byte[32]), new byte[0]);
    assertEquals(1, fires.get());

    // Entering epoch 1002 → fires again.
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1002), new byte[32]), new byte[0]);
    assertEquals(2, fires.get());
  }

  @Test
  void enactCallbackAppliesCandidatePparamsEachBoundary() {
    // HE-B1 flip: the enact-callback ctor APPLIES each boundary's candidate pparams (vs the
    // monitor-only default which applies nothing). Verifies the flip hook is invoked with the
    // computed candidate.
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    long bootstrap = 1000;
    java.util.List<byte[]> applied = new java.util.ArrayList<>();
    RatifyMonitor m =
        new RatifyMonitor(
            epochs,
            bootstrap,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            (Credential c) -> 0L,
            Map::of,
            () -> PPARAMS,
            bestEffortInputs(),
            applied::add);

    // Before the first monitored boundary: nothing applied.
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(bootstrap), new byte[32]), new byte[0]);
    assertTrue(applied.isEmpty());

    // Entering bootstrap+1: the candidate pparams are applied (empty gov ⇒ unchanged pparams).
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001), new byte[32]), new byte[0]);
    assertEquals(1, applied.size());
    assertArrayEquals(PPARAMS, applied.get(0), "candidate (unchanged) pparams applied each boundary");
  }

  /**
   * AD29: a throw from {@code onOutcome} at a tally boundary must not leave the boundary's proposal
   * prune undone. {@code relation} has already advanced there, so an enacted parent-less action
   * (TreasuryWithdrawals, InfoAction) still in the live set would be tabled and ratified again.
   * The prune is retried on the following blocks, to completion exactly once.
   */
  @Test
  void ad29_throwingOnOutcomeIsRetriedUntilTheBoundaryPruneCompletes() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    AtomicInteger attempts = new AtomicInteger();
    AtomicInteger completed = new AtomicInteger();
    RatifyMonitor m =
        RatifyMonitor.pointAware(
            epochs,
            1000,
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            (Credential c) -> 0L,
            Map::of,
            () -> PPARAMS,
            bestEffortInputs(),
            (epoch, pparams) -> {},
            (point, outcome) -> {
              if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("onOutcome fails at the boundary (test)");
              }
              completed.incrementAndGet();
            });
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1000), new byte[32]), new byte[0]);
    assertEquals(0, attempts.get(), "before the first monitored boundary");

    // The boundary block: onOutcome throws (attempt 1); the epoch is skipped, nothing completed.
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001), new byte[32]), new byte[0]);
    assertEquals(1, attempts.get());
    assertEquals(0, completed.get(), "(-) the throw left the prune undone for now");

    // The next blocks retry it (attempt 2 throws again, attempt 3 succeeds) ...
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001) + 10, new byte[32]), new byte[0]);
    assertEquals(2, attempts.get());
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001) + 20, new byte[32]), new byte[0]);
    assertEquals(3, attempts.get());
    assertEquals(1, completed.get(), "(+) the prune completes once the sink succeeds");

    // ... and a completed prune is never repeated (it would double-subtract treasury withdrawals).
    m.applyBlock(new LedgerPoint(epochs.firstSlotOf(1001) + 30, new byte[32]), new byte[0]);
    assertEquals(3, attempts.get(), "regression AD29: no re-run after success");
    assertEquals(1, completed.get());
  }
}
