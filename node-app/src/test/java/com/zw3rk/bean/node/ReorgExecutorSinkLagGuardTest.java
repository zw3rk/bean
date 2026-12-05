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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ReorgExecutorSinkLagGuardTest {
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  @Test
  void missingAppliedPointCannotAuthorizeLiveLedgerRead() {
    BuiltBlock parent = emptyBlock(0, 100, new byte[0], 1);
    BuiltBlock candidate = emptyBlock(1, 200, parent.hash(), 2);
    BlockValidator validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator, MultiPeerBranchLedgerGate.Mode.ENFORCE, false);
    var verdict = gate.validate(parent.point(), true, List.of(candidate.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        verdict.decision());
    assertTrue(verdict.refuse());
  }

  @Test
  void publishedTipWaitsForDerivedLedgerThenRetries(@TempDir Path dir) {
    MultiForkUtxoSink sink =
        new MultiForkUtxoSink(new MultiForkUtxo(new MemorySettled(), "main"), "main", null, null, 8, 8);
    BuiltBlock base = emptyBlock(0, 100, new byte[0], 1);
    BuiltBlock forged = emptyBlock(1, 200, base.hash(), 2);
    BuiltBlock candidate = emptyBlock(2, 300, forged.hash(), 3);
    sink.applyBlock(base.point(), base.raw());
    BlockValidator validator = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    validator.setEpochOfSlot(slot -> 0L);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            validator,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, validator, null, null));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.addBlock(base.stored());
      db.addBlock(forged.stored()); // Forge publishes before applying its derived sinks.
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              headers -> Optional.of(List.of(candidate.forkBlock())),
              false,
              512,
              4L << 20,
              1L << 20,
              null);
      executor.setBranchLedgerValidator(gate);

      var held = executor.executeReport(forged.hash(), List.of(candidate.header()));
      assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, held.outcome());
      assertArrayEquals(forged.hash(), db.tip().orElseThrow().hash());
      assertEquals(base.point(), sink.appliedPoint().orElseThrow());
      assertEquals(0L, gate.validatedBranches());

      // Equal slots are not enough: the derived ledger may still name a competing block.
      BuiltBlock competing = emptyBlock(1, 200, base.hash(), 9);
      sink.applyBlock(competing.point(), competing.raw());
      var wrongHash = executor.executeReport(forged.hash(), List.of(candidate.header()));
      assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, wrongHash.outcome());
      sink.rollbackTo(base.point());
      sink.applyBlock(forged.point(), forged.raw());
      var retried = executor.executeReport(forged.hash(), List.of(candidate.header()));
      assertEquals(ChainSelection.Outcome.SWITCHED, retried.outcome());
      assertArrayEquals(candidate.hash(), db.tip().orElseThrow().hash());
      assertEquals(candidate.point(), sink.appliedPoint().orElseThrow());
    }
  }

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0) // invalid_transactions
            .toByteArray();
    return built(raw);
  }

  private static BuiltBlock built(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    ChainDb.Block stored =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            rawBlock);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new BuiltBlock(
        rawBlock, header, stored, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw,
      BlockHeader header,
      ChainDb.Block stored,
      LedgerPoint point,
      ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<com.zw3rk.bean.storage.UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(
          new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
