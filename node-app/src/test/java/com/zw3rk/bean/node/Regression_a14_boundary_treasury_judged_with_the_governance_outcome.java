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

import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.SLOTS;
import static com.zw3rk.bean.node.Ws58ChainFixtures.WITHDRAWAL;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.Point;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A14: the first block of an epoch declares the treasury the epoch boundary leaves, and the judge
 * compares it with that treasury even while a governance proposal is pending.
 *
 * <p>The rule: {@code validateTreasuryValue txBody (chainAccountState ^. casTreasuryL)} on the
 * Phase2Valid arm of LEDGER (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:380, :458-470}; relays {@code
 * cardano-ledger-conway-1.22.1.0} {@code :394, :472-484}), against the account state of the ticked
 * ledger: EPOCH has already paid the enacted treasury withdrawals ({@code
 * Conway/Rules/Epoch.hs:213-246, :303-304}) and moved the deposits of removed proposals whose
 * return account is not registered into the treasury ({@code :331-354}).
 *
 * <p>The defect: bean folds the boundary inside the fold of the epoch's first block, so the judge
 * of that block reads a view of the transition run beforehand (FS-J2). That view was run without
 * the boundary's governance outcome, because asking the RATIFY monitor for it changes the monitor;
 * so while any proposal was pending the judge did not compare a declared {@code
 * current_treasury_value} at all, and a block declaring any treasury was taken.
 *
 * <p>The chain is {@link Ws58ChainFixtures}' from-genesis chain, booted as production boots it: a
 * TreasuryWithdrawals PW and a ParameterChange P1 are tabled and voted in epoch 0, and the boundary
 * into epoch 2 enacts both. The judged block is the first block of epoch 2.
 */
final class Regression_a14_boundary_treasury_judged_with_the_governance_outcome {

  private static final EpochSchedule SCHEDULE = EpochSchedule.forNetwork("preview");
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xA1), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The node, folded to the last block of epoch 1: the next block opens epoch 2. */
  private static Ws56GenesisChainFixtures.Node beforeTheBoundary(Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    assertEquals(1, node.sigma().currentEpoch());
    assertTrue(
        node.wiring().governanceTracker().govState().proposal(Ws58ChainFixtures.PW).isPresent(),
        "fixture: the treasury withdrawal is still pending");
    return node;
  }

  private static long treasury(Ws56GenesisChainFixtures.Node node) {
    return node.sigma().ledgerState().pots().map(Pots::treasury).orElseThrow();
  }

  /** The treasury after the boundary into epoch 2, read off a real fold of its first block. */
  private static long treasuryAfterTheBoundary(Path dir) {
    Ws56GenesisChainFixtures.Node reference = beforeTheBoundary(dir);
    Ws58ChainFixtures.apply(reference.sink(), ENACTING_BLOCK);
    return treasury(reference);
  }

  /** The block judge of {@code node}, wired as the boot wires it. */
  private static BlockValidator judge(Ws56GenesisChainFixtures.Node node) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(SPENT, UtxoEntry.ofCoin(10_000_000L));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    StatefulValidationWiring.wireLedgerStateIntoMempool(
        node.sigma(), new Mempool(new HashMap<>(), null, -1, 1 << 20), v);
    v.setGovStateSource(node.wiring().governanceTracker()::govState);
    v.setEpochOfSlot(SCHEDULE::epochOf);
    v.setDRepDelegations(c -> true);
    v.setEnactedProtocolMajor(() -> 10);
    return v;
  }

  /** The first block of epoch 2, one transaction declaring {@code treasury}. */
  private static ConwayBlockBody declaring(long treasury) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5A),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(10_000_000L))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            treasury,
            List.of(),
            List.of());
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  private static final long FIRST_SLOT = SLOTS[ENACTING_BLOCK];
  private static final byte[] FIRST_HASH = filled(32, 0x77);

  @Test
  void aTreasuryTheBoundaryDoesNotLeaveIsRefusedWhileAProposalIsPending(@TempDir Path dir) {
    long after = treasuryAfterTheBoundary(dir.resolve("reference"));
    Ws56GenesisChainFixtures.Node node = beforeTheBoundary(dir.resolve("judged"));
    long before = treasury(node);
    assertEquals(before - WITHDRAWAL, after, "fixture: the boundary pays the enacted withdrawal");

    BlockValidator v = judge(node);
    // The treasury of the parent state, before the boundary paid PW: the network refuses it.
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> v.check(FIRST_SLOT, FIRST_HASH, declaring(before)));
    assertEquals(MonitoredRule.TREASURY_VALUE.name(), v.lastRejectionCause().orElseThrow());
    assertTrue(refused.getMessage().contains("ConwayTreasuryValueMismatch"), refused.getMessage());
    assertTrue(v.monitoredJudged(MonitoredRule.TREASURY_VALUE) > 0, "the value was compared");
    assertEquals(0, v.boundaryAbstained(), "and nothing was left unjudged");
    assertEquals(1, node.sigma().currentEpoch(), "the judge did not move the tracker");
  }

  @Test
  void theTreasuryTheBoundaryLeavesIsAccepted(@TempDir Path dir) {
    long after = treasuryAfterTheBoundary(dir.resolve("reference"));
    Ws56GenesisChainFixtures.Node node = beforeTheBoundary(dir.resolve("judged"));
    BlockValidator v = judge(node);
    assertTrue(v.check(FIRST_SLOT, FIRST_HASH, declaring(after)));
  }

  // ── the judge leaves the RATIFY monitor exactly as it was ────────────────────────────────────

  /** Every instance field of the monitor, as it is now (see {@link #assertUnchanged}). */
  private static Map<Field, Object> fields(RatifyMonitor monitor) throws IllegalAccessException {
    Map<Field, Object> out = new LinkedHashMap<>();
    for (Field f : RatifyMonitor.class.getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers())) {
        continue;
      }
      f.setAccessible(true);
      Object value = f.get(monitor);
      out.put(f, value instanceof Collection<?> c ? new ArrayList<Object>(c) : value);
    }
    return out;
  }

  /**
   * Primitives equal, every reference the same object, every collection the same objects in the
   * same order: nothing was replaced, added or removed.
   */
  private static void assertUnchanged(Map<Field, Object> before, Map<Field, Object> after) {
    assertEquals(before.keySet(), after.keySet());
    for (Map.Entry<Field, Object> e : before.entrySet()) {
      Field f = e.getKey();
      Object was = e.getValue();
      Object is = after.get(f);
      if (f.getType().isPrimitive()) {
        assertEquals(was, is, f.getName());
      } else if (was instanceof List<?> wasList && is instanceof List<?> isList) {
        assertEquals(wasList.size(), isList.size(), f.getName());
        for (int i = 0; i < wasList.size(); i++) {
          assertSame(wasList.get(i), isList.get(i), f.getName() + "[" + i + "]");
        }
      } else {
        assertSame(was, is, f.getName());
      }
    }
  }

  /** The encoded pulser freezes the monitor holds for epochs 0 to 2 (empty: none). */
  private static List<Optional<byte[]>> freezes(RatifyMonitor monitor) {
    List<Optional<byte[]>> out = new ArrayList<>();
    for (long epoch = 0; epoch <= 2; epoch++) {
      out.add(
          monitor.exportPulserSidecar(Point.at(epoch * Ws58ChainFixtures.EPOCH + 1, FIRST_HASH)));
    }
    return out;
  }

  private static void assertSameBytes(List<Optional<byte[]>> was, List<Optional<byte[]>> is) {
    assertEquals(was.size(), is.size());
    for (int i = 0; i < was.size(); i++) {
      assertEquals(was.get(i).isPresent(), is.get(i).isPresent(), "freeze of epoch " + i);
      if (was.get(i).isPresent()) {
        assertArrayEquals(was.get(i).get(), is.get(i).get(), "freeze of epoch " + i);
      }
    }
  }

  private static byte[] checkpoint(Ws56GenesisChainFixtures.Node node) {
    return LedgerStateCheckpointCodec.encode(node.sigma().ledgerState().snapshot());
  }

  @Test
  void judgingTheFirstBlockLeavesTheMonitorAndTheFoldAsTheyWere(@TempDir Path dir)
      throws Exception {
    Ws56GenesisChainFixtures.Node judged = beforeTheBoundary(dir.resolve("judged"));
    Ws56GenesisChainFixtures.Node plain = beforeTheBoundary(dir.resolve("plain"));
    RatifyMonitor monitor = judged.monitor();
    List<Optional<byte[]>> freezesBefore = freezes(monitor);
    assertTrue(freezesBefore.get(1).isPresent(), "fixture: the pulser of epoch 1 is frozen");
    assertTrue(freezesBefore.get(2).isEmpty(), "fixture: the pulser of epoch 2 is not");
    Map<Field, Object> fieldsBefore = fields(monitor);
    byte[] checkpointBefore = checkpoint(judged);
    List<String> updatesBefore = List.copyOf(judged.updates());

    BlockValidator v = judge(judged);
    assertTrue(v.check(FIRST_SLOT, FIRST_HASH, declaring(treasury(judged) - WITHDRAWAL)));

    assertSameBytes(freezesBefore, freezes(monitor));
    assertUnchanged(fieldsBefore, fields(monitor));
    assertArrayEquals(checkpointBefore, checkpoint(judged), "σ is as it was");
    assertEquals(updatesBefore, judged.updates(), "no enacted parameter update was delivered");

    // The fold that follows is the fold of a node no judge asked.
    Ws58ChainFixtures.apply(judged.sink(), ENACTING_BLOCK);
    Ws58ChainFixtures.apply(plain.sink(), ENACTING_BLOCK);
    assertArrayEquals(checkpoint(plain), checkpoint(judged));
    assertSameBytes(freezes(plain.monitor()), freezes(judged.monitor()));
    assertEquals(plain.updates(), judged.updates());
    assertEquals(plain.monitor().relation(), judged.monitor().relation());
    assertEquals(plain.monitor().observedTipEpoch(), judged.monitor().observedTipEpoch());
  }

  // ── the RATIFY query itself ──────────────────────────────────────────────────────────────────

  @Test
  void theQueryAnswersWhatTheFoldsFourAsksAnswerAndChangesNothing(@TempDir Path dir)
      throws Exception {
    Ws56GenesisChainFixtures.Node asked = beforeTheBoundary(dir.resolve("asked"));
    Ws56GenesisChainFixtures.Node folded = beforeTheBoundary(dir.resolve("folded"));
    RatifyMonitor monitor = asked.monitor();
    List<Optional<byte[]>> freezesBefore = freezes(monitor);
    Map<Field, Object> fieldsBefore = fields(monitor);
    List<String> updatesBefore = List.copyOf(asked.updates());

    LedgerStateTracker.BoundaryGovernance answer =
        monitor.boundaryGovernanceForEpoch(2).orElseThrow();

    // Byte for byte: the pulsers it holds encode as before, and no field moved.
    assertSameBytes(freezesBefore, freezes(monitor));
    assertUnchanged(fieldsBefore, fields(monitor));
    assertEquals(updatesBefore, asked.updates(), "the parameter-update sink was not called");
    // Asking twice gives the same answer: nothing the first ask did is read by the second.
    assertEquals(
        answer.enactedIds(), monitor.boundaryGovernanceForEpoch(2).orElseThrow().enactedIds());

    assertEquals(
        java.util.Set.of(Ws58ChainFixtures.P1, Ws58ChainFixtures.PW),
        java.util.Set.copyOf(answer.enactedIds()));
    assertEquals(Map.of(Ws58ChainFixtures.RETURN_CRED, WITHDRAWAL), answer.treasuryWithdrawals());
    assertEquals(1, answer.parameterUpdates().size(), "P1's update");

    // The four asks the fold makes, in the Conway order (LedgerStateTracker.advanceEpochTo), on a
    // twin that was never queried.
    RatifyMonitor live = folded.monitor();
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> withdrawals =
        live.enactedTreasuryWithdrawalsForEpoch(2);
    List<com.zw3rk.bean.ledger.conway.Governance.GovActionId> enacted =
        live.enactedIdsForEpoch(2);
    List<com.zw3rk.bean.ledger.conway.Governance.GovActionId> removed =
        live.removedDueToEnactmentForEpoch(2);
    List<byte[]> updates = live.enactedParameterUpdatesForEpoch(2);
    assertEquals(withdrawals, answer.treasuryWithdrawals());
    assertEquals(enacted, List.copyOf(answer.enactedIds()));
    assertEquals(removed, List.copyOf(answer.removedDueToEnactment()));
    assertEquals(updates.size(), answer.parameterUpdates().size());
    for (int i = 0; i < updates.size(); i++) {
      assertArrayEquals(updates.get(i), answer.parameterUpdates().get(i));
    }
  }

  /** A monitor whose suppliers fail if read: the answers below must come from its own state. */
  private static RatifyMonitor bare(long bootstrapEpoch) {
    return new RatifyMonitor(
        SCHEDULE,
        bootstrapEpoch,
        com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation.ROOT,
        () -> com.zw3rk.bean.ledger.conway.GovState.EMPTY,
        () -> {
          throw new AssertionError("delegation read");
        },
        c -> {
          throw new AssertionError("stake read");
        },
        () -> {
          throw new AssertionError("pool stake read");
        },
        () -> {
          throw new AssertionError("pparams read");
        },
        e -> {
          throw new AssertionError("inputs read");
        });
  }

  @Test
  void theQueryHasNoAnswerWhereTheFoldTalliesACaptureOfItsOwn() {
    // The monitor's first boundary, with no snapshot outcome and no pulser frozen before it: the
    // fold tallies the capture it takes at its own instant, which cannot be read before it.
    assertEquals(Optional.empty(), bare(5).boundaryGovernanceForEpoch(6));
    // A later boundary with no pulser frozen before it: the fold enacts nothing.
    assertEquals(
        Optional.of(LedgerStateTracker.BoundaryGovernance.NONE),
        bare(5).boundaryGovernanceForEpoch(7));
  }

  @Test
  void theQueryAnswersTheSnapshotsOwnOutcomeForItsBoundary() {
    RatifyMonitor monitor = bare(5);
    com.zw3rk.bean.ledger.conway.Governance.GovActionId id =
        new com.zw3rk.bean.ledger.conway.Governance.GovActionId(filled(32, 0x31), 0);
    monitor.seedSnapshotOutcome(
        6,
        new com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome(
            new byte[0],
            com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation.ROOT,
            List.of(id),
            List.of()));
    LedgerStateTracker.BoundaryGovernance answer =
        monitor.boundaryGovernanceForEpoch(6).orElseThrow();
    assertEquals(List.of(id), List.copyOf(answer.enactedIds()));
    // The governance state tables nothing, so nothing is withdrawn, updated or removed with it.
    assertEquals(Map.of(), answer.treasuryWithdrawals());
    assertEquals(List.of(), answer.parameterUpdates());
    assertEquals(List.of(), List.copyOf(answer.removedDueToEnactment()));
  }
}
