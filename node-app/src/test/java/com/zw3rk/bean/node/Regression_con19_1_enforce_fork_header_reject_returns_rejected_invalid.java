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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON19-1: under enforce, a preferred fork branch whose header fails {@link HeaderMonitor}
 * validation must come back as {@link SinglePeerForkReorg.Result#REJECTED_INVALID} — never as a
 * {@link HeaderValidationException} escaping {@link SinglePeerForkReorg#offer} — with the buffer
 * cleared, the forge-defer snapshot cleared, and the rejected tip tombstoned so its children are
 * rejected consistently.
 */
final class Regression_con19_1_enforce_fork_header_reject_returns_rejected_invalid {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  @Test
  void enforcedForkHeaderRejectionReturnsRejectedInvalidAndTombstonesTheTip(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1, 0);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2, 0);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3, 0);
      BuiltBlock own3 = emptyBlock(3, 400, own2.hash(), 4, 0);
      adopt(db, sink, monitor, b0, b1, own2, own3);

      monitor.setEnforce(true);
      SinglePeerForkReorg reorg = validatingReorg(db, sink, monitor);

      // The network's competing branch starts strictly shorter: buffered, not judged.
      BuiltBlock fork2 = emptyBlock(2, 301, b1.hash(), 9, 0);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          reorg.offer(fork2.forkBlock(), fork2.header()),
          "a strictly shorter competing branch is buffered");
      assertEquals(1, reorg.bufferedBlockCount());
      assertTrue(
          reorg.forgeShouldDeferToNetworkBranch(),
          "sanity: a buffered branch defers the forge before the rejection");

      // At equal height the branch is preferred and judged — and its tip skips the opcert counter
      // (0 → 2), which enforce refuses. The offer must report REJECTED_INVALID, not throw.
      BuiltBlock fork3 = emptyBlock(3, 401, fork2.hash(), 10, 2);
      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(fork3.forkBlock(), fork3.header()),
          "an enforce-refused fork header rejects the branch without throwing");
      assertEquals(0, reorg.bufferedBlockCount(), "the rejected branch is cleared");
      assertFalse(
          reorg.forgeShouldDeferToNetworkBranch(),
          "the rejected branch must not keep deferring the forge");
      assertArrayEquals(own3.hash(), db.tip().orElseThrow().hash(), "canonical tip is untouched");
      assertEquals(own3.point(), sink.appliedPoint().orElseThrow(), "sink is untouched");

      // A child extending the rejected tip is rejected consistently, without retention.
      BuiltBlock child = emptyBlock(4, 402, fork3.hash(), 11, 0);
      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(child.forkBlock(), child.header()),
          "a child of the rejected tip is rejected without re-validation");
      assertEquals(0, reorg.bufferedBlockCount(), "the tombstoned child retains nothing");
      assertFalse(reorg.forgeShouldDeferToNetworkBranch());
      assertArrayEquals(own3.hash(), db.tip().orElseThrow().hash(), "canonical tip is untouched");
    }
  }

  @Test
  void enforcedValidPreferredForkBranchSwitches(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MultiForkUtxoSink sink = sink(new MemorySettled(), null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1, 0);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2, 0);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3, 0);
      BuiltBlock own3 = emptyBlock(3, 400, own2.hash(), 4, 0);
      adopt(db, sink, monitor, b0, b1, own2, own3);

      monitor.setEnforce(true);
      SinglePeerForkReorg reorg = validatingReorg(db, sink, monitor);

      BuiltBlock fork2 = emptyBlock(2, 301, b1.hash(), 9, 0);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, reorg.offer(fork2.forkBlock(), fork2.header()));
      BuiltBlock fork3 = emptyBlock(3, 401, fork2.hash(), 10, 1);
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(fork3.forkBlock(), fork3.header()),
          "a valid preferred branch still switches under enforce");
      assertArrayEquals(fork3.hash(), db.tip().orElseThrow().hash());
      assertEquals(fork3.point(), sink.appliedPoint().orElseThrow());
      assertFalse(reorg.forgeShouldDeferToNetworkBranch(), "buffer cleared after the switch");
    }
  }

  private static SinglePeerForkReorg validatingReorg(
      ChainDb db, MultiForkUtxoSink sink, HeaderMonitor monitor) {
    return new SinglePeerForkReorg(
        db,
        sink,
        true,
        new SinglePeerValidationWindow(
            monitor,
            sink,
            new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
            null,
            null));
  }

  private static MultiForkUtxoSink sink(MemorySettled settled, LedgerPoint base) {
    MultiForkUtxo forks = new MultiForkUtxo(settled, "main");
    return new MultiForkUtxoSink(forks, "main", null, base, 8, 8);
  }

  private static HeaderMonitor acceptingMonitor() {
    PraosNonces initial =
        new PraosNonces(
            new Nonce(SyntheticConwayChain.filled(32, 0x11)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        initial,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(8),
        HeaderMonitor.SLOTS_PER_KES_PERIOD,
        HeaderMonitor.MAX_KES_EVOLUTIONS,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
  }

  private static void adopt(
      ChainDb db, MultiForkUtxoSink sink, HeaderMonitor monitor, BuiltBlock... blocks) {
    for (BuiltBlock block : blocks) {
      db.addBlock(block.stored());
      sink.applyBlock(block.point(), block.raw());
      monitor.check(block.header());
    }
  }

  private static BuiltBlock emptyBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, long opcertCounter) {
    byte[] header =
        SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, opcertCounter);
    return built(header, emptyBodyBlock(header));
  }

  private static byte[] emptyBodyBlock(byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0) // invalid_transactions
        .toByteArray();
  }

  private static BuiltBlock built(byte[] rawHeader, byte[] rawBlock) {
    BlockView view = BlockView.decode(rawBlock);
    BlockHeader header = view.header();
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
    private final Map<UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(new UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) throws IOException {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
