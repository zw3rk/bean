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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * A Haskell node refusing a tx only because it lacks the tx's inputs (its parent has not reached
 * it yet) is {@code node_lacks_inputs}, not a disagreement. Live reasons from the leios producer,
 * 2026-11-02, and the PHASE2 differential's once-per-tx count.
 */
class Phase2OracleLacksInputsTest {

  private static final HexFormat HEX = HexFormat.of();

  /** The live AllInputsAreSpent reason: [[7, [[3]]]]. */
  private static final String ALL_SPENT = "818207818103";

  private static final String INPUT_SET =
      "d9010281" + "82" + "5820" + "ab".repeat(32) + "00"; // #6.258([[txid, 0]])

  /** [1,[1,[0,[utxoTag, rest...]]]] with the already-encoded {@code utxoBody} after the tag. */
  private static String utxoFailure(int utxoTag, String restFields, int fields) {
    return "82" + "01" + "82" + "01" + "82" + "00" + String.format("%02x", 0x80 + fields)
        + String.format("%02x", utxoTag) + restFields;
  }

  /** The live shape: BadInputsUTxO then collateral failures consequent on the missing input. */
  private static final String BAD_INPUTS_LIVE =
      "8182" + "07" + "84"
          + utxoFailure(1, INPUT_SET, 2)
          + utxoFailure(11, "0000", 3)
          + utxoFailure(19, "0000", 3)
          + utxoFailure(6, "820000", 2);

  private static byte[] hex(String h) {
    return HEX.parseHex(h);
  }

  @Test
  void allInputsAreSpentIsLackingInputs() {
    assertTrue(NodeRefusalClassifier.nodeLacksInputs(hex(ALL_SPENT)));
  }

  @Test
  void badInputsWithItsCollateralConsequencesIsLackingInputs() {
    assertTrue(NodeRefusalClassifier.nodeLacksInputs(hex(BAD_INPUTS_LIVE)));
    assertTrue(
        NodeRefusalClassifier.nodeLacksInputs(
            hex("818207" + "81" + utxoFailure(1, INPUT_SET, 2))), "BadInputs alone");
  }

  @Test
  void anythingElseKeepsTheOldClassification() {
    // BadInputs plus a real verdict (UtxosFailure tag 0, the phase-2 failure) is a disagreement.
    assertFalse(
        NodeRefusalClassifier.nodeLacksInputs(
            hex("818207" + "82" + utxoFailure(1, INPUT_SET, 2) + utxoFailure(0, "00", 2))));
    // A consequence alone, without a BadInputs, is not "lacks inputs".
    assertFalse(
        NodeRefusalClassifier.nodeLacksInputs(hex("818207" + "81" + utxoFailure(11, "0000", 3))));
    // AllInputsAreSpent beside a real verdict.
    assertFalse(
        NodeRefusalClassifier.nodeLacksInputs(
            hex("818207" + "82" + "8103" + utxoFailure(5, "00", 2))));
    // MempoolFailure text, wrong era, empty list.
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("8182078182026178")));
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("818206" + "81" + "8103")));
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("81820780")));
  }

  @Test
  void malformedReasonsKeepTheOldClassification() {
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(null));
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(new byte[0]));
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("820102")));
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("8182078181"))); // truncated
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex(ALL_SPENT + "00"))); // trailing byte
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("9f8207819f8103ffff"))); // indefinite
    assertFalse(NodeRefusalClassifier.nodeLacksInputs(hex("ff")));
  }

  private static Phase2SubmitOracle.Job job(Phase2InclusionDifferential.Verdict v) {
    byte[] tx = B4Rig.pay(B4Rig.fund(new HashMap<>(), 0, 5_000_000), 300_000, 4_700_000);
    return Phase2SubmitOracle.jobForTesting(new byte[32], v, tx);
  }

  @Test
  void theOracleCountsLackingInputsApartAndRetriesOnce() {
    AtomicLong clock = new AtomicLong(1_000_000_000_000L);
    List<Phase2SubmitOracle.Result> answers =
        new ArrayList<>(
            List.of(
                new Phase2SubmitOracle.Result(false, hex(ALL_SPENT)), // lacks
                new Phase2SubmitOracle.Result(false, hex(BAD_INPUTS_LIVE)), // lacks
                new Phase2SubmitOracle.Result(
                    false,
                    hex(
                        "818207"
                            + "82"
                            + utxoFailure(1, INPUT_SET, 2)
                            + utxoFailure(0, "00", 2))),
                new Phase2SubmitOracle.Result(false, new byte[] {(byte) 0x82, 1, 2}),
                new Phase2SubmitOracle.Result(true, null), // retry 1 -> admitted
                new Phase2SubmitOracle.Result(false, hex(ALL_SPENT)))); // retry 2 still lacks
    Phase2SubmitOracle o = new Phase2SubmitOracle(g -> answers.remove(0), clock::get, 1_000);
    try {
      o.handle(job(Phase2InclusionDifferential.Verdict.VALID));
      o.handle(job(Phase2InclusionDifferential.Verdict.SCRIPT_FAILED));
      assertEquals(2, o.cross(Phase2SubmitOracle.Cross.NODE_LACKS_INPUTS));
      assertEquals(0, o.cross(Phase2SubmitOracle.Cross.BEAN_ADMITS_NODE_REFUSES));
      assertEquals(0, o.cross(Phase2SubmitOracle.Cross.AGREE_INVALID));
      assertEquals(2, o.retriesScheduled());
      // A real disagreement (BadInputs beside a phase-2 failure) is still one.
      o.handle(job(Phase2InclusionDifferential.Verdict.VALID));
      // A malformed reason keeps the old classification.
      o.handle(job(Phase2InclusionDifferential.Verdict.VALID));
      assertEquals(2, o.cross(Phase2SubmitOracle.Cross.BEAN_ADMITS_NODE_REFUSES));
      // Not due yet: nothing is submitted.
      o.runDueRetry();
      assertEquals(2, answers.size());
      clock.addAndGet(2_000_000_000L);
      o.runDueRetry(); // admitted: a real verdict now
      o.runDueRetry(); // still lacks: not counted again, not re-queued
      assertEquals(1, o.cross(Phase2SubmitOracle.Cross.AGREE_VALID));
      assertEquals(1, o.retriesStillLacking());
      assertEquals(2, o.cross(Phase2SubmitOracle.Cross.NODE_LACKS_INPUTS));
      o.runDueRetry();
      assertEquals(0, answers.size());
      StringBuilder sb = new StringBuilder();
      o.prometheus(sb);
      assertTrue(sb.toString().contains("cross=\"node_lacks_inputs\"} 2"));
    } finally {
      o.close();
    }
  }

  private static final long H = 100;

  private static byte[] id(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    return b;
  }

  private static Phase2InclusionDifferential differential() {
    Phase2InclusionDifferential d = new Phase2InclusionDifferential(slot -> slot / 100_000, H);
    d.setHeld(id -> false); // nothing is ever in the mempool when asked
    return d;
  }

  @Test
  void aTxReBookedAndLeftAgainCountsNeverCarriedOnce() {
    Phase2InclusionDifferential d = differential();
    d.record(id(0x28), Phase2InclusionDifferential.Verdict.VALID);
    d.sweepLeft(1000);
    d.sweepLeft(1000 + H); // past the horizon: final
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    // Re-admitted (judged again) and left again: the same txid is not counted twice.
    d.record(id(0x28), Phase2InclusionDifferential.Verdict.VALID);
    d.sweepLeft(1000 + H + 10);
    d.sweepLeft(1000 + 3 * H);
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(0, d.pendingDeparted());
    d.record(id(0x29), Phase2InclusionDifferential.Verdict.VALID);
    d.sweepLeft(1000 + 3 * H + 1);
    d.sweepLeft(1000 + 5 * H);
    assertEquals(2, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
  }

  @Test
  void aDepartedTxIsProvisionalAndCarriedWithinTheHorizonIsAgree() {
    Phase2InclusionDifferential d = differential();
    d.record(id(1), Phase2InclusionDifferential.Verdict.VALID);
    d.sweepLeft(1000); // left bean's mempool (e.g. DROP-ON-REVALIDATE after a rollback)
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(1, d.pendingDeparted());
    // The network carries it later, inside the horizon.
    d.onBlock(1000 + H / 2, new com.zw3rk.bean.ledger.conway.ConwayBlockBody(List.of()),
        List.of(id(1)));
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(0, d.pendingDeparted());
    // Past the horizon nothing is finalised for it, and a rollback re-carry is not counted twice.
    d.sweepLeft(1000 + 10 * H);
    d.onBlock(1000 + 10 * H + 1, new com.zw3rk.bean.ledger.conway.ConwayBlockBody(List.of()),
        List.of(id(1)));
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(1, d.recarried());
    assertEquals(0, d.unseen());
  }

  @Test
  void aDepartedTxNeverCarriedPastTheHorizonIsFinal() {
    Phase2InclusionDifferential d = differential();
    d.record(id(2), Phase2InclusionDifferential.Verdict.VALID);
    d.sweepLeft(1000);
    d.sweepLeft(1000 + H - 1);
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(1, d.pendingDeparted());
    d.sweepLeft(1000 + H);
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
    assertEquals(0, d.pendingDeparted());
    // Carried after being finalised: recognised as a re-carry, not unseen, not counted again.
    d.onBlock(1000 + H + 5, new com.zw3rk.bean.ledger.conway.ConwayBlockBody(List.of()),
        List.of(id(2)));
    assertEquals(1, d.recarried());
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
  }

  @Test
  void thePendingSetIsBoundedOldestFirst() {
    Phase2InclusionDifferential d = differential();
    int cap = Phase2InclusionDifferential.PENDING_CAP;
    int total = cap + Phase2InclusionDifferential.SWEEP_MAX;
    for (int i = 0; i < total; i += Phase2InclusionDifferential.SWEEP_MAX) {
      for (int j = i; j < i + Phase2InclusionDifferential.SWEEP_MAX; j++) {
        byte[] b = new byte[32];
        b[0] = (byte) (j >> 8);
        b[1] = (byte) j;
        d.record(b, Phase2InclusionDifferential.Verdict.VALID);
      }
      d.sweepLeft(1000);
    }
    assertEquals(cap, d.pendingDeparted());
    assertEquals(total - cap, d.pendingCapped());
    assertEquals(
        total - cap, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
  }

  /** E47: the depth-16 rollback shape: carried, rolled back, resubmitted, carried again. */
  @Test
  void aResubmittedAndCarriedTxIsRecarriedNotCountedTwice() {
    Phase2InclusionDifferential d = differential();
    byte[] tx = id(0x31);
    byte[] child = id(0x32);
    d.record(tx, Phase2InclusionDifferential.Verdict.VALID);
    d.record(child, Phase2InclusionDifferential.Verdict.VALID);
    carry(d, 1000, tx, child);
    assertEquals(2, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    // The rollback returns both; the client resubmits them, and bean judges them afresh.
    d.record(tx, Phase2InclusionDifferential.Verdict.VALID);
    d.record(child, Phase2InclusionDifferential.Verdict.VALID);
    carry(d, 1010, tx, child);
    assertEquals(2, d.outcome(Phase2InclusionDifferential.Outcome.AGREE), "counted once");
    assertEquals(2, d.recarried());
    assertEquals(0, d.unseen());
    assertEquals(0, d.outcome(Phase2InclusionDifferential.Outcome.ADMITTED_NEVER_CARRIED));
  }

  /** E47 control: a repeat that disagrees with bean is evidence and is still counted. */
  @Test
  void aResubmittedTxThatDisagreesOnTheSecondCarryIsStillCounted() {
    Phase2InclusionDifferential d = differential();
    byte[] tx = id(0x33);
    d.record(tx, Phase2InclusionDifferential.Verdict.VALID);
    carry(d, 1000, tx);
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    // Resubmitted; bean's scripts now fail, and the network carries it valid.
    d.record(tx, Phase2InclusionDifferential.Verdict.SCRIPT_FAILED);
    carry(d, 1010, tx);
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.SAFE_DIRECTION));
    assertEquals(1, d.outcome(Phase2InclusionDifferential.Outcome.AGREE));
    assertEquals(0, d.recarried());
  }

  private static void carry(Phase2InclusionDifferential d, long slot, byte[]... ids) {
    d.onBlock(
        slot,
        new com.zw3rk.bean.ledger.conway.ConwayBlockBody(List.of()),
        List.of(ids));
  }
}
