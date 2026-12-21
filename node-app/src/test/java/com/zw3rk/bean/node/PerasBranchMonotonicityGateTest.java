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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertVoters;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.storage.ChainDb;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * R3 C-1 multi-peer half: {@link MultiPeerBranchLedgerGate} enforces branch-scoped Peras cert
 * monotonicity PRE-COMMIT, anchored at the branch ancestor (never the adopted tip), before either
 * judging path can adopt the branch. A regressing fork is INVALID/refused untouched; a fork whose
 * certs increase from the ancestor passes the monotonicity gate even when its round is at or
 * below the adopted tip's latest round.
 */
final class PerasBranchMonotonicityGateTest {

  private static byte[] filled32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static byte[] certSegment(long round) {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(0, PerasVoteEligibilityProof.persistent());
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 3);
    var cert = new PerasCert(new PerasRoundNo(round), PerasBoostedBlock.origin(), new PerasCertVoters(voters), sig);
    return new CborWriter().writeBytes(cert.encode()).toByteArray();
  }

  private static ReorgCoordinator.ForkBlock fork(
      long blockNo, long slot, byte[] prevHash, Long certRound) {
    var built =
        SyntheticLeiosBlocks.v2Block(
            blockNo, slot, prevHash, null, false, null, List.of(),
            certRound == null ? null : certSegment(certRound));
    byte[] hash = built.headerHash();
    var stored = new ChainDb.Block(blockNo, slot, hash, prevHash, built.block(), built.block());
    return new ReorgCoordinator.ForkBlock(stored, new LedgerPoint(slot, hash), built.block());
  }

  @Test
  void regressingBranchRefusedPreCommitWhileAncestorValidForkPassesMonotonicity() {
    // Adopted chain for the tracker: A1 (slot 2000, cert 20) -> A2 (slot 2100, cert 22).
    var tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    tracker.setPerasTrackingEnabled(true);
    byte[] a1Hash = filled32(0xA1);
    byte[] a2Hash = filled32(0xA2);
    LedgerPoint a1 = new LedgerPoint(2000, a1Hash);
    tracker.recordPerasCertOnChain(a1, new PerasRoundNo(20));
    tracker.recordPerasCertOnChain(new LedgerPoint(2100, a2Hash), new PerasRoundNo(22));

    var validator = new BlockValidator(new java.util.HashMap<>(), new ProtocolParams(0, 0), 0);
    var ancestors = new AnchoredBranchLedger(null, validator, tracker, null);
    var gate =
        new MultiPeerBranchLedgerGate(
            validator, MultiPeerBranchLedgerGate.Mode.ENFORCE, false, ancestors);

    // Adversarial fork anchored at A1: B1 cert 22 (> anchor 20) then B2 cert 21 regresses
    // in-branch. Refused pre-commit: INVALID + refuse under ENFORCE, before any ancestor judge.
    var b1 = fork(2, 2050, a1Hash, 22L);
    var b2 = fork(3, 2150, b1.stored().hash(), 21L);
    var regressing = gate.validate(a1, false, List.of(b1, b2));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, regressing.decision(), regressing.detail());
    assertTrue(regressing.refuse(), "ENFORCE refuses a regressing branch pre-commit");
    assertTrue(
        regressing.detail().contains("monotonicity"),
        "refusal names the monotonicity gate: " + regressing.detail());

    // Valid competing fork B1 cert 22 anchored at A1 (latest 20): passes monotonicity even
    // though 22 equals the adopted tip A2's round. It then reaches the ancestor judge, which
    // here reports STATE_UNAVAILABLE (no UTxO ancestor wired in this unit harness) — crucially
    // NOT an INVALID monotonicity refusal.
    var valid = gate.validate(a1, false, List.of(fork(2, 2050, a1Hash, 22L)));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        valid.decision(),
        "ancestor-valid fork passes monotonicity (judge unavailable in this harness): "
            + valid.detail());

    // Forward extension against the live tip (latest 22): a cert-21 forward block regresses
    // against the tip-anchored running latest and is refused pre-commit too.
    var forward = gate.validate(null, true, List.of(fork(3, 2200, a2Hash, 21L)));
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, forward.decision(), forward.detail());
    assertTrue(forward.refuse());
    assertTrue(forward.detail().contains("monotonicity"), forward.detail());
  }
}
