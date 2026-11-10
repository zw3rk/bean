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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X28: under {@code --monitor} the branch judge follows the follow. The linear follow adopts a
 * block unless {@link BlockValidator#check} throws; a monitor-only validator counts a divergence
 * and returns {@code false} without throwing, so the judge must accept the branch and leave the
 * divergence visible in the validator's counter. Monitoring never changes what is adopted.
 */
final class Regression_x28_monitor_branch_judge_follows_the_follow {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A one-transaction block spending {@code spent}, paying 999_900 out of a 1_000_000 input. */
  private static ConwayBlockBody block(Transaction.Input spent) {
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
            new Governance.TxGovernance(List.of(), Map.of()));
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
  void aMonitorOnlyJudgeAcceptsADivergentBlockAndCountsTheDivergence() {
    Transaction.Input present = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input missing = new Transaction.Input(filled(32, 0x02), 0);
    BlockValidator monitor = new BlockValidator(live(present), new ProtocolParams(0, 0), 0, false);
    assertFalse(
        monitor.check(10, block(missing)),
        "premise: the monitor-only validator reports a divergence");
    long before = monitor.phase1DivergenceCount();
    assertTrue(
        SinglePeerValidationWindow.accepts(monitor, 10, block(missing)),
        "the linear follow adopts this block, so the monitor-only judge must too");
    assertEquals(before + 1, monitor.phase1DivergenceCount(), "the divergence is still counted");
  }

  @Test
  void anEnforcingJudgeStillRefusesTheSameBlock() {
    Transaction.Input present = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input missing = new Transaction.Input(filled(32, 0x02), 0);
    BlockValidator enforcing = new BlockValidator(live(present), new ProtocolParams(0, 0), 0, true);
    assertFalse(SinglePeerValidationWindow.accepts(enforcing, 10, block(missing)));
  }
}
