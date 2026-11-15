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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * DEEP-STACK: judging a forward branch reads it against scratch overlays of the tip's state, so a
 * {@link StackOverflowError} inside the judge is that branch's. It escaped the gate's {@code catch
 * (RuntimeException)}, and fork selection — where the gate runs — halts the node for any Error, in
 * MONITOR (the default, whose verdict is only logged) as in ENFORCE. The branch is now judged
 * INVALID: refused under ENFORCE, adopted-and-counted under MONITOR, the node going on in both.
 *
 * <p>The overflow is injected through the tip's UTxO view, which the judge reads for the branch's
 * inputs: after the CBOR-DEPTH fixes no block within the body-size limit overflows.
 */
final class Regression_deep_stack_gate_judge_is_not_fatal {

  /** A tip UTxO view whose every lookup overflows, counting the lookups. */
  private static final class OverflowingView extends AbstractMap<Transaction.Input, UtxoEntry> {
    final AtomicInteger lookups = new AtomicInteger();

    @Override
    public UtxoEntry get(Object key) {
      lookups.incrementAndGet();
      throw new StackOverflowError();
    }

    @Override
    public boolean containsKey(Object key) {
      lookups.incrementAndGet();
      throw new StackOverflowError();
    }

    @Override
    public Set<Map.Entry<Transaction.Input, UtxoEntry>> entrySet() {
      return Set.of();
    }
  }

  /** A one-transaction Conway block: one input, one output, a fee, no witnesses. */
  private static ReorgCoordinator.ForkBlock oneTxBlock() {
    byte[] txIn = new byte[32];
    Arrays.fill(txIn, (byte) 0x31);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0x22);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txIn)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(4_000_000L)
            .writeUInt(2)
            .writeUInt(200_000L)
            .toByteArray();
    byte[] header =
        SyntheticConwayChain.header(
            1, 10, SyntheticConwayChain.filled(32, 1), 7, SyntheticConwayChain.filled(32, 0x41), 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(body)
            .writeArrayHeader(1)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    var h = BlockView.decode(raw).header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), raw),
        new LedgerPoint(h.slot(), h.headerHash()),
        raw);
  }

  private static ChainDbReorgExecutor.BranchLedgerValidator.Verdict judge(
      MultiPeerBranchLedgerGate.Mode mode, OverflowingView view) {
    BlockValidator validator = new BlockValidator(view, null, -1, true);
    MultiPeerBranchLedgerGate gate = MultiPeerBranchLedgerGate.configure(validator, mode, false);
    return gate.validate(/* forwardExtend= */ true, List.of(oneTxBlock()));
  }

  /**
   * (-) MONITOR: the overflow is an INVALID verdict that is logged, not adopted-blocking, no halt.
   */
  @Test
  void monitorJudgesTheBranchInvalidAndGoesOn() {
    OverflowingView view = new OverflowingView();
    var verdict = judge(MultiPeerBranchLedgerGate.Mode.MONITOR, view);
    assertTrue(view.lookups.get() > 0, "the judge reached the overflowing lookup");
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
    assertFalse(verdict.refuse(), "monitor observes, it does not refuse");
    assertTrue(verdict.detail().contains("StackOverflowError"), verdict.detail());
  }

  /** (-) ENFORCE: the overflowing branch is refused, as a throwing validator's branch is. */
  @Test
  void enforceRefusesTheBranch() {
    OverflowingView view = new OverflowingView();
    var verdict = judge(MultiPeerBranchLedgerGate.Mode.ENFORCE, view);
    assertTrue(view.lookups.get() > 0);
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, verdict.decision());
    assertTrue(verdict.refuse());
  }
}
