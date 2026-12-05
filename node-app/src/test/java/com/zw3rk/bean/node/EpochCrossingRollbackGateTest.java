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
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S6-1: a rollback branch must be judged in full before ENFORCE can admit it. */
final class EpochCrossingRollbackGateTest {
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(new EmptySettled(), "main"), "main", null, null, 8, 8);
  private final ReorgCoordinator.ForkBlock ancestor = block(0, 10, new byte[0], false);
  private final ReorgCoordinator.ForkBlock ownTip = block(1, 20, ancestor.point().hash(), false);

  EpochCrossingRollbackGateTest() {
    for (var b : List.of(ancestor, ownTip)) {
      sink.applyBlock(b.point(), b.rawBlock());
    }
  }

  @Test
  void emptyExaminedPrefixCannotValidateNewEpochTransactions() {
    var unjudged = block(1, 100, ancestor.point().hash(), true);
    assertHeld(List.of(unjudged));
  }

  @Test
  void cleanExaminedPrefixCannotValidateNewEpochSuffix() {
    var clean = block(1, 30, ancestor.point().hash(), false);
    var unjudged = block(2, 100, clean.point().hash(), true);
    assertHeld(List.of(clean, unjudged));
  }

  @Test
  void sameEpochRollbackStillValidates() {
    var clean = block(1, 30, ancestor.point().hash(), false);
    var gate = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    var verdict = gate.validate(ancestor.point(), false, List.of(clean));
    assertEquals(ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID, verdict.decision());
    assertFalse(verdict.refuse());
    assertEquals(1, gate.validatedBranches());
    assertEquals(0, gate.boundaryUnjudged());
  }

  @Test
  void monitorStillReportsPartialWithoutRefusing() {
    var gate = gate(MultiPeerBranchLedgerGate.Mode.MONITOR);
    var verdict =
        gate.validate(
            ancestor.point(), false, List.of(block(1, 100, ancestor.point().hash(), true)));
    assertFalse(verdict.refuse());
    assertEquals(1, gate.boundaryUnjudged());
    assertEquals(0, gate.validatedBranches());
    assertEquals(1, gate.validatedPartialBranches());
  }

  private void assertHeld(List<ReorgCoordinator.ForkBlock> branch) {
    var gate = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    // Retrying the same candidate is allowed: missing epoch state is not permanent invalidity.
    for (int attempt = 1; attempt <= 2; attempt++) {
      var verdict = gate.validate(ancestor.point(), false, branch);
      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
          verdict.decision());
      assertTrue(verdict.refuse());
      assertEquals(attempt, gate.boundaryUnjudged());
      assertEquals(attempt, gate.unavailableBranches());
      assertEquals(0, gate.divergentBranches());
      assertEquals(0, gate.validatedBranches());
      assertEquals(0, gate.validatedPartialBranches());
      assertEquals(ownTip.point(), sink.appliedPoint().orElseThrow());
    }
  }

  private MultiPeerBranchLedgerGate gate(MultiPeerBranchLedgerGate.Mode mode) {
    var validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    validator.setEpochOfSlot(slot -> slot / 100);
    return MultiPeerBranchLedgerGate.configure(
        validator,
        mode,
        false,
        new AnchoredBranchLedger(sink, validator, null, null).withBoundaryCut());
  }

  private static ReorgCoordinator.ForkBlock block(
      long number, long slot, byte[] parent, boolean missingInput) {
    byte[] header = SyntheticConwayChain.header(number, slot, parent, (int) slot, ISSUER, 0);
    var writer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(missingInput ? 1 : 0);
    if (missingInput) {
      // Well-shaped transaction with a nonexistent input: it must never reach adoption unjudged.
      writer
          .writeMapHeader(3)
          .writeUInt(0)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(SyntheticConwayChain.filled(32, 0x7c))
          .writeUInt(0)
          .writeUInt(1)
          .writeArrayHeader(0)
          .writeUInt(2)
          .writeUInt(0);
    }
    writer.writeArrayHeader(missingInput ? 1 : 0);
    if (missingInput) {
      writer.writeMapHeader(0);
    }
    byte[] raw = writer.writeMapHeader(0).writeArrayHeader(0).toByteArray();
    byte[] hash = BlockView.decode(raw).header().headerHash();
    var stored =
        new ChainDb.Block(
            number,
            slot,
            hash,
            parent,
            SyntheticConwayChain.ns8Header(number, slot, parent, (int) slot, ISSUER, 0),
            raw);
    return new ReorgCoordinator.ForkBlock(stored, new LedgerPoint(slot, hash), raw);
  }

  private static final class EmptySettled implements SettledStore {
    @Override
    public UtxoLookup lookup(byte[] txId, long index) {
      return UtxoLookup.ABSENT;
    }

    @Override
    public void put(byte[] txId, long index, byte[] value, long slot) {}

    @Override
    public void delete(byte[] txId, long index, long slot) {}

    @Override
    public UtxoRun flush(long slot) {
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return Long.MIN_VALUE;
    }
  }
}
