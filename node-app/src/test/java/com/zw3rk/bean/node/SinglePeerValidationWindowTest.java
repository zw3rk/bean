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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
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
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** H-01: the non-linking single-peer path validates exact candidate state before switching. */
final class SinglePeerValidationWindowTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  @Test
  void invalidCandidateLeavesChainSinkAndHeaderStateUntouched(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor expected = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);
      adoptHeaders(expected, b0, b1, own2);

      BuiltBlock invalid = blockWithTx(2, 300, b1.hash(), 9, missingInputTx());
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_INVALID,
          reorg.offer(invalid.forkBlock(), invalid.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash(), "canonical tip is untouched");
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow(), "sink is untouched");
      assertEquals(expected.nonces(), monitor.nonces(), "speculative nonce fold was discarded");
    }
  }

  @Test
  void validBoundedBranchSwitchesAndNextHeaderUsesCandidateNonce(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      HeaderMonitor expected = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      BuiltBlock own3 = emptyBlock(3, 400, own2.hash(), 4);
      adopt(db, sink, monitor, b0, b1, own2, own3);

      byte[] spendSeed = SyntheticConwayChain.filled(32, 0x33);
      byte[] spendVkey = Ed25519.derivePublicKey(spendSeed);
      byte[] spentId = SyntheticConwayChain.filled(32, 0x6A);
      settled.put(spentId, 0, keyTxOut(Blake2b.hash224(spendVkey), 1_000), 0);
      byte[] spendingBody = spendingTx(spentId, 0, 1_000);
      BuiltBlock candidate2 =
          blockWithTx(
              2,
              300,
              b1.hash(),
              12,
              spendingBody,
              vkeyWitness(spendVkey, Ed25519.sign(spendSeed, ConwayTx.txId(spendingBody))));
      BuiltBlock candidate3 = emptyBlock(3, 400, candidate2.hash(), 13);
      adoptHeaders(expected, b0, b1, candidate2, candidate3);
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED,
          reorg.offer(candidate2.forkBlock(), candidate2.header()));
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(candidate3.forkBlock(), candidate3.header()));
      assertArrayEquals(candidate3.hash(), db.tip().orElseThrow().hash());
      assertEquals(candidate3.point(), sink.appliedPoint().orElseThrow());
      assertEquals(
          Optional.empty(), sink.selectedHandle().get(spentId, 0), "the valid spend was applied");
      assertEquals(
          true,
          sink.selectedHandle().get(ConwayTx.txId(spendingBody), 0).isPresent(),
          "the valid spend's output was created");
      assertEquals(expected.nonces(), monitor.nonces(), "candidate nonce became the live nonce");

      BuiltBlock next = emptyBlock(4, 500, candidate3.hash(), 14);
      expected.check(next.header());
      monitor.check(next.header());
      assertEquals(
          expected.nonces(), monitor.nonces(), "the first post-switch header continues exactly");
    }
  }

  @Test
  void validPoolRegistrationUsesExactAncestorMembershipAndRemainsLive(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      LedgerStateTracker ledger =
          new LedgerStateTracker(
              new com.zw3rk.bean.ledger.conway.LedgerState(),
              EpochSchedule.forNetwork("preview"));
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      byte[] poolSeed = SyntheticConwayChain.filled(32, 0x4A);
      byte[] poolVkey = Ed25519.derivePublicKey(poolSeed);
      byte[] poolId = Blake2b.hash224(poolVkey);
      byte[] canonicalSpentId = SyntheticConwayChain.filled(32, 0x59);
      settled.put(canonicalSpentId, 0, keyTxOut(poolId, 1_000), 0);
      byte[] canonicalRegistrationBody = poolRegistrationTx(canonicalSpentId, poolId, 1_000);
      BuiltBlock own2 =
          blockWithTx(
              2,
              300,
              b1.hash(),
              3,
              canonicalRegistrationBody,
              vkeyWitness(
                  poolVkey, Ed25519.sign(poolSeed, ConwayTx.txId(canonicalRegistrationBody))));
      adopt(db, sink, monitor, b0, b1, own2);
      ledger.applyBlock(b0.point(), b0.raw());
      ledger.applyBlock(b1.point(), b1.raw());
      ledger.applyBlock(own2.point(), own2.raw());

      byte[] spentId = SyntheticConwayChain.filled(32, 0x5A);
      settled.put(spentId, 0, keyTxOut(poolId, 1_000), 0);
      byte[] registrationBody = poolRegistrationTx(spentId, poolId, 900);
      BuiltBlock registration =
          blockWithTx(
              2,
              300,
              b1.hash(),
              10,
              registrationBody,
              vkeyWitness(poolVkey, Ed25519.sign(poolSeed, ConwayTx.txId(registrationBody))));
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0, 0, 100), 0),
                  ledger,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED,
          reorg.offer(registration.forkBlock(), registration.header()));
      assertArrayEquals(registration.hash(), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void branchAcrossProtocolParameterEpochFailsClosed(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      MemorySettled settled = new MemorySettled();
      MultiForkUtxoSink sink = sink(settled, null);
      BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
      BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
      BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);
      adopt(db, sink, monitor, b0, b1, own2);

      BuiltBlock nextEpoch = emptyBlock(2, 86_400, b1.hash(), 9);
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor,
                  sink,
                  new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0),
                  null,
                  null));

      assertEquals(
          SinglePeerForkReorg.Result.REJECTED_STATE_UNAVAILABLE,
          reorg.offer(nextEpoch.forkBlock(), nextEpoch.header()));
      assertArrayEquals(own2.hash(), db.tip().orElseThrow().hash());
      assertEquals(own2.point(), sink.appliedPoint().orElseThrow());
    }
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
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership) -> true);
  }

  private static void adopt(
      ChainDb db, MultiForkUtxoSink sink, HeaderMonitor monitor, BuiltBlock... blocks) {
    for (BuiltBlock block : blocks) {
      db.addBlock(block.stored());
      sink.applyBlock(block.point(), block.raw());
      monitor.check(block.header());
    }
  }

  private static void adoptHeaders(HeaderMonitor monitor, BuiltBlock... blocks) {
    for (BuiltBlock block : blocks) {
      monitor.check(block.header());
    }
  }

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    return built(header, emptyBodyBlock(header));
  }

  private static BuiltBlock blockWithTx(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    return blockWithTx(
        blockNo, slot, prevHash, vrfByte, txBody, new CborWriter().writeMapHeader(0).toByteArray());
  }

  private static BuiltBlock blockWithTx(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody, byte[] witnessSet) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnessSet)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(header, raw);
  }

  private static byte[] emptyBodyBlock(byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(4)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] missingInputTx() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(SyntheticConwayChain.filled(32, 0x7A))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(29, 0x61))
        .writeUInt(1)
        .writeUInt(1)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] spendingTx(byte[] txId, long index, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(coin))
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] poolRegistrationTx(byte[] spentId, byte[] poolId, long outputCoin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spentId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(outputCoin))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(SyntheticConwayChain.filled(32, 0x22))
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(SyntheticConwayChain.filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] keyTxOut(byte[] paymentKeyHash, long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(paymentKeyHash, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] vkeyWitness(byte[] vkey, byte[] signature) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(signature)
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
