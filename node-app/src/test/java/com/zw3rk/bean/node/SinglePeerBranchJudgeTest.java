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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The single-peer branch judge must agree with the linear follow: a block whose only phase-1 report
 * is the monitor-only {@code ProposalDepositIncorrect} (stale govActionDeposit) is acceptable under
 * enforcement, because the chain's block already paid the deposit the network required. Rule:
 * cardano-ledger {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:526} at a8202cd7f3
 * (same rule at {@code Gov.hs:537} in conway-1.22.1.0; the check is equality with
 * ppGovActionDeposit of the parameters in force, which bean can only approximate while its
 * parameters are stale).
 */
final class SinglePeerBranchJudgeTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ProtocolParams govDeposit(long deposit) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, deposit);
  }

  private static ConwayBlockBody block(Transaction.Input spent, boolean withProposal) {
    List<Governance.ProposalProcedure> proposals =
        withProposal
            ? List.of(
                new Governance.ProposalProcedure(
                    100, filled(29, 0xE0), new Governance.GovAction.InfoAction()))
            : List.of();
    Transaction tx =
        new Transaction(
            filled(32, 0x33),
            List.of(spent),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(999_900))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(proposals, Map.of()));
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  private static Map<Transaction.Input, UtxoEntry> live(Transaction.Input spent) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(spent, UtxoEntry.ofCoin(1_000_000));
    return live;
  }

  @Test
  void aStaleProposalDepositAloneDoesNotMakeAnEnforcedBranchBlockInvalid() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    BlockValidator enforcing = new BlockValidator(live(spent), govDeposit(200), 0, true);
    assertTrue(
        SinglePeerValidationWindow.accepts(enforcing, 10, block(spent, true)),
        "check() does not throw: the linear follow adopts this block, so the judge must too");
  }

  @Test
  void aRealPhase1DivergenceStillMakesTheBlockInvalid() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input missing = new Transaction.Input(filled(32, 0x02), 0);
    BlockValidator enforcing = new BlockValidator(live(spent), govDeposit(100), 0, true);
    assertFalse(SinglePeerValidationWindow.accepts(enforcing, 10, block(missing, false)));
  }

  @Test
  void aMonitorOnlyValidatorFollowsTheFollowAndAcceptsADivergentBlock() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    BlockValidator monitor = new BlockValidator(live(spent), govDeposit(200), 0, false);
    assertTrue(
        SinglePeerValidationWindow.accepts(monitor, 10, block(spent, true)),
        "X28: a monitor never changes what is adopted; the divergence is counted by check()");
  }
}
