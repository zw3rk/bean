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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Stage D1: {@link ChainSelection} — bean's own fork choice over a single peer's candidate. We pin
 * the policy: switch only when the candidate is strictly preferred by the Praos {@link ChainOrder}
 * (so an adversarial peer's shorter/worse fork is never adopted), and propagate the executor's
 * outcome (including REJECTED_TOO_DEEP — the &gt;k case the caller uses to flag the peer). The
 * execution itself is a fake here; {@link ChainDbReorgExecutorTest} covers the real wiring.
 */
final class ChainSelectionTest {

  private static final byte[] ANCHOR = filled(32, 0x00);
  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Records whether/how it was invoked and returns a configured outcome. */
  private static final class FakeExecutor implements ChainSelection.ReorgExecutor {
    final ChainSelection.Outcome outcome;
    boolean invoked = false;
    byte[] gotAncestor;
    List<BlockHeader> gotBranch;

    FakeExecutor(ChainSelection.Outcome outcome) {
      this.outcome = outcome;
    }

    @Override
    public ChainSelection.Outcome execute(byte[] commonAncestorHash, List<BlockHeader> branch) {
      invoked = true;
      gotAncestor = commonAncestorHash;
      gotBranch = branch;
      return outcome;
    }
  }

  private static BlockHeader header(long blockNo, long slot, byte[] issuer, long issueNo, int vrf) {
    byte[] raw = new byte[] {(byte) blockNo, (byte) slot, (byte) vrf, (byte) issueNo};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        ANCHOR,
        issuer,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        issueNo,
        9L,
        0L,
        raw);
  }

  /** A one-header candidate fragment whose tip is the given view. */
  private static CandidateFragment candidateWithTip(
      long blockNo, long slot, byte[] issuer, long issueNo, int vrf) {
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 100);
    frag.extend(header(blockNo, slot, issuer, issueNo, vrf));
    return frag;
  }

  private static SelectView ourTip(long blockNo, long slot, byte[] issuer, long issueNo, int vrf) {
    return new SelectView(blockNo, slot, issuer, issueNo, filled(64, vrf));
  }

  @Test
  void aLongerCandidateIsSwitchedTo() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.SWITCHED);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);

    CandidateFragment cand = candidateWithTip(101, 50, ISSUER_B, 0, 0xFF); // longer, worse VRF
    assertEquals(
        ChainSelection.Outcome.SWITCHED,
        selection.consider(ourTip(100, 49, ISSUER_A, 0, 0x10), cand));
    assertTrue(exec.invoked, "a longer chain triggers the switch regardless of VRF");
    assertArrayEquals(ANCHOR, exec.gotAncestor);
    assertEquals(1, exec.gotBranch.size());
  }

  @Test
  void aShorterCandidateIsKept() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.SWITCHED);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);
    CandidateFragment cand =
        candidateWithTip(99, 50, ISSUER_B, 0, 0x00); // shorter, even with low VRF
    assertEquals(
        ChainSelection.Outcome.KEPT, selection.consider(ourTip(100, 49, ISSUER_A, 0, 0x80), cand));
    assertFalse(exec.invoked, "a shorter chain is never adopted");
  }

  @Test
  void anEqualLengthWorseVrfForkIsKept() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.SWITCHED);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);
    // Same length, different issuer, within the slot window, but the candidate's VRF is larger.
    CandidateFragment cand = candidateWithTip(100, 51, ISSUER_B, 0, 0x90);
    assertEquals(
        ChainSelection.Outcome.KEPT, selection.consider(ourTip(100, 50, ISSUER_A, 0, 0x40), cand));
    assertFalse(exec.invoked);
  }

  @Test
  void anEqualLengthBetterVrfForkIsSwitchedTo() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.SWITCHED);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);
    CandidateFragment cand = candidateWithTip(100, 51, ISSUER_B, 0, 0x20); // smaller VRF in-window
    assertEquals(
        ChainSelection.Outcome.SWITCHED,
        selection.consider(ourTip(100, 50, ISSUER_A, 0, 0x80), cand));
    assertTrue(exec.invoked);
  }

  @Test
  void anEmptyCandidateIsKept() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.SWITCHED);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);
    CandidateFragment empty = new CandidateFragment(ANCHOR, h -> true, 100);
    assertEquals(
        ChainSelection.Outcome.KEPT, selection.consider(ourTip(100, 50, ISSUER_A, 0, 0x10), empty));
    assertFalse(exec.invoked, "a peer that has not advanced offers nothing to switch to");
  }

  @Test
  void aTooDeepForkOutcomeIsPropagatedSoTheCallerCanFlagThePeer() {
    FakeExecutor exec = new FakeExecutor(ChainSelection.Outcome.REJECTED_TOO_DEEP);
    ChainSelection selection = new ChainSelection(ChainOrder.conway(), exec);
    CandidateFragment cand = candidateWithTip(101, 50, ISSUER_B, 0, 0x10); // preferred (longer)
    assertEquals(
        ChainSelection.Outcome.REJECTED_TOO_DEEP,
        selection.consider(ourTip(100, 49, ISSUER_A, 0, 0x10), cand));
    assertTrue(exec.invoked, "a preferred-but-too-deep fork still reaches the executor");
  }
}
