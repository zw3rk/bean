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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for finding <b>A1</b> of the 2026-09-08 adversarial review, pinning the <b>ledger
 * judgement</b> half: an ordered candidate branch must be judged the way the chain would apply it —
 * block {@code i+1} against the state block {@code i} left behind — and a valid prefix must be
 * distinguishable from the suffix that broke.
 *
 * <p>The commit-seam contract (a refused branch mutates nothing) is pinned separately in {@link
 * Regression_a1_multipeer_branch_ledger_gate}; the gate's policy in {@link
 * Regression_a1_branch_gate_policy}.
 *
 * <p><b>Why threading is the crux.</b> {@code BlockValidator.divergences} allocates a throwaway
 * overlay per block, which is right for judging one adopted block against the live view and wrong
 * for a branch: a second block spending an output the first block created would be reported as
 * spending a non-existent input. The first test below is exactly that false-reject, shown against
 * the per-block path and shown absent on the branch path.
 */
final class Regression_a1_branch_ledger_threading {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A script-locked output — spendable without a vkey witness, so inputs stay the subject. */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  private static ConwayBlockBody body(Transaction tx) {
    return new ConwayBlockBody(List.of(blockTx(tx)));
  }

  private static final byte[] TX1 = Blake2b.hash256(new byte[] {1});
  private static final byte[] TX2 = Blake2b.hash256(new byte[] {2});

  /** A live view holding exactly one spendable output. */
  private static Map<Transaction.Input, UtxoEntry> liveWithSeed(Transaction.Input seed) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(seed, UtxoEntry.ofCoin(2_000_000));
    return live;
  }

  // ── Threading: block i+1 must see what block i created ───────────────────────────────────────

  @Test
  void aLaterBlockCannotRespendWhatAnEarlierBlockAlreadyConsumed() {
    // The security-relevant direction of threading. Block 10 consumes the seed; block 11 tries to
    // consume the SAME seed. Threaded through one overlay the second spend must be caught, because
    // the first block's consumption is visible to it.
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);

    Transaction first = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);
    Transaction respend = new Transaction(TX2, List.of(seed), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    List<String> branch =
        v.branchDivergencesFromLiveTip(
            List.of(
                new BlockValidator.BranchBlock(10, body(first)),
                new BlockValidator.BranchBlock(11, body(respend))));

    assertFalse(branch.isEmpty(), "a branch that double-spends across its own blocks must be caught");
    assertTrue(
        branch.stream().allMatch(d -> d.startsWith("slot 11:")),
        "the first spend is legitimate; only the re-spend diverges: " + branch);
  }

  @Test
  void thatSameRespendIsInvisibleWhenTheBlocksAreJudgedIndependently() {
    // The control that shows the previous test is not vacuous, and states the pre-A1 gap exactly:
    // judged one block at a time against the live view, the second block still sees the seed as
    // unspent and reports nothing. Only a threaded branch catches it.
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);

    Transaction first = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);
    Transaction respend = new Transaction(TX2, List.of(seed), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    assertTrue(v.divergences(10, body(first)).isEmpty(), "the first spend is fine either way");
    assertTrue(
        v.divergences(11, body(respend)).isEmpty(),
        "per-block validation cannot see the earlier block's spend — this is the gap A1 closes");
  }

  @Test
  void aLaterBlockResolvesAnInputAnEarlierBlockCreated() {
    // The other direction: block 11 spends an output block 10 created. The input must RESOLVE — a
    // threaded branch must not report it as unknown. (The output here is script-locked, so the
    // spend still wants a script witness; what this pins is that the failure is the witness and
    // NOT "input not found", i.e. the UTxO threading did its job.)
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);

    Transaction tx1 = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);
    Transaction tx2 =
        new Transaction(TX2, List.of(new Transaction.Input(TX1, 0)), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    List<String> branch =
        v.branchDivergencesFromLiveTip(
            List.of(
                new BlockValidator.BranchBlock(10, body(tx1)),
                new BlockValidator.BranchBlock(11, body(tx2))));

    assertTrue(
        branch.stream().noneMatch(d -> d.contains("input not")),
        "the input block 10 created must resolve for block 11: " + branch);
  }

  // ── Valid prefix, invalid suffix ─────────────────────────────────────────────────────────────

  @Test
  void aValidPrefixIsAcceptedAndOnlyTheBrokenSuffixIsReported() {
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);

    Transaction good = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);
    // The suffix spends an input that exists nowhere: not live, not created by the prefix.
    Transaction bad =
        new Transaction(
            TX2, List.of(new Transaction.Input(filled(32, 0xDD), 0)), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    List<String> branch =
        v.branchDivergencesFromLiveTip(
            List.of(
                new BlockValidator.BranchBlock(20, body(good)),
                new BlockValidator.BranchBlock(21, body(bad))));

    assertFalse(branch.isEmpty(), "the invalid suffix must be reported");
    assertTrue(
        branch.stream().allMatch(d -> d.startsWith("slot 21:")),
        "only the suffix diverges, and each entry names the block it came from: " + branch);
  }

  @Test
  void anEntirelyValidBranchReportsNothing() {
    // POSITIVE control for the whole path.
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);
    Transaction tx1 = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    assertEquals(
        List.of(),
        v.branchDivergencesFromLiveTip(List.of(new BlockValidator.BranchBlock(30, body(tx1)))));
  }

  @Test
  void anEmptyBranchReportsNothing() {
    BlockValidator v = new BlockValidator(new HashMap<>(), null, -1);
    assertEquals(List.of(), v.branchDivergencesFromLiveTip(List.of()));
  }

  @Test
  void branchValidationDoesNotMutateTheLiveView() {
    // The branch is judged over an overlay; the caller's live map must be untouched whatever the
    // verdict, because the executor may go on to refuse the branch entirely.
    Transaction.Input seed = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = liveWithSeed(seed);
    int before = live.size();

    Transaction tx1 = new Transaction(TX1, List.of(seed), List.of(out(2_000_000)), 0);
    Transaction tx2 =
        new Transaction(TX2, List.of(new Transaction.Input(TX1, 0)), List.of(out(2_000_000)), 0);

    BlockValidator v = new BlockValidator(live, null, -1);
    v.branchDivergencesFromLiveTip(
        List.of(
            new BlockValidator.BranchBlock(40, body(tx1)),
            new BlockValidator.BranchBlock(41, body(tx2))));

    assertEquals(before, live.size(), "the live view is read-only during branch validation");
    assertTrue(live.containsKey(seed), "and the seed it started with is still there");
  }
}
