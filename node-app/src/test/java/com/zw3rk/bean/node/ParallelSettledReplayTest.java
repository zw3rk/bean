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
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast-restart RCA part 3 (lode/research/consensus/fast-restart-rca.md) — the boot-time settled-chain
 * replay must be <b>CPU-bound</b> (parallel decode across cores) yet produce state <b>byte-identical</b>
 * to the single-threaded {@link SettledSinkReplay} it accelerates. Any divergence orphans the
 * producer's blocks (it forges with this σ/η/UTxO), so the oracle here is the proven serial fold: the
 * same local chain, folded serially and via {@link ParallelSettledReplay}, must land the identical
 * UTxO liveness + σ (pool registration + delegated stake) + applied point.
 *
 * <p>Covers the four gates: (1) UTxO + σ parity vs the serial fold; (2) determinism across parallel
 * runs (parallel non-determinism must not leak into the result); (3) an intra-batch spend dependency
 * (a block spending an output created by an earlier block in the SAME parallel-decoded batch); (4) an
 * epoch-boundary crossing during the replay (the σ mark/set/go rotation stays correctly ordered).
 */
final class ParallelSettledReplayTest {

  private static final int NET = 0;
  private static final HexFormat HEX = HexFormat.of();

  // ── gate 1: UTxO + σ parity with the serial fold (real SnapshotUtxoLsm + LedgerStateTracker) ──

  @Test
  void parallelFoldMatchesSerialFoldUtxoAndSigma(@TempDir Path dir) throws Exception {
    // A chain that exercises BOTH the UTxO fold (funding → A → B spend chain) and the σ fold (a pool
    // registration + a funded, delegated credential). The serial and parallel drivers walk the SAME
    // on-disk chain; their resulting live UTxO + σ must be identical.
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 9_489_000_000L);
    Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);

    byte[] poolId = fill(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = fill(28, 0x55);

    byte[] outA0 = conwayTxOut(enterpriseAddr(9), 1_000_000);
    byte[] bodyA = txBody(List.of(funding), List.of(outA0));
    byte[] txIdA = ConwayTx.txId(bodyA);
    Transaction.Input a0 = new Transaction.Input(txIdA, 0);
    byte[] outB0 = conwayTxOut(enterpriseAddr(10), 400_000);
    byte[] bodyB = txBody(List.of(a0), List.of(outB0));
    Transaction.Input b0 = new Transaction.Input(ConwayTx.txId(bodyB), 0);

    LedgerPoint snapshot = new LedgerPoint(100, hashFor(0));

    // The on-disk settled chain the prior run left: [101 reg, 102 A, 103 B].
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] regBlock =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(cred, poolId));
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), regBlock));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), conwayBlockWithTx(bodyA)));
    db.addBlock(new ChainDb.Block(2, 103, hashFor(3), hashFor(2), bareHeader(), conwayBlockWithTx(bodyB)));

    // (a) SERIAL control.
    Composite serial = newComposite(dir.resolve("serial"), funding.txId(), fundingOut, snapshot);
    long serialFolded = SettledSinkReplay.rebuild(db, serial.sink(), snapshot);

    // (b) PARALLEL under test.
    Composite parallel = newComposite(dir.resolve("parallel"), funding.txId(), fundingOut, snapshot);
    long parallelFolded = ParallelSettledReplay.rebuild(db, parallel.sink(), snapshot);
    db.close();

    assertEquals(3L, serialFolded, "serial folds the whole residue");
    assertEquals(serialFolded, parallelFolded, "parallel folds exactly the same block count");

    // UTxO liveness must match the serial fold for every probed input — the byte-exact correctness gate.
    for (Transaction.Input in : List.of(funding, a0, b0)) {
      assertEquals(
          serial.utxo().liveView().containsKey(in),
          parallel.utxo().liveView().containsKey(in),
          "UTxO liveness of " + in + " must match the serial fold");
    }
    // Hand-computed ground truth: A spends funding→A0, B spends A0→B0, so only B0 is live.
    assertFalse(parallel.utxo().liveView().containsKey(funding), "funding spent by A");
    assertFalse(parallel.utxo().liveView().containsKey(a0), "A0 spent by B");
    assertTrue(parallel.utxo().liveView().containsKey(b0), "B0 live");

    // σ must match the serial fold: same pool registration + same delegated stake.
    assertEquals(
        serial.tracker().isPoolRegistered(poolHex),
        parallel.tracker().isPoolRegistered(poolHex),
        "pool registration must match the serial fold");
    assertTrue(parallel.tracker().isPoolRegistered(poolHex), "the historical pool-reg is rebuilt");
    assertEquals(
        serial.tracker().liveDelegatedStake(poolHex),
        parallel.tracker().liveDelegatedStake(poolHex),
        "delegated σ must match the serial fold byte-for-byte");
    assertEquals(100L, parallel.tracker().liveDelegatedStake(poolHex), "σ = the funded+delegated 100");

    // The sink advanced to the settled tip on both paths.
    assertEquals(
        serial.utxo().currentPoint().slot(),
        parallel.utxo().currentPoint().slot(),
        "both drivers advance the sink to the same tip");
    assertEquals(103L, parallel.utxo().currentPoint().slot(), "advanced to the chain-store tip");
    serial.close();
    parallel.close();
  }

  // ── gate 2: determinism across parallel runs ───────────────────────────────────────────────────

  @Test
  void parallelFoldIsDeterministicAcrossRuns(@TempDir Path dir) throws Exception {
    // Parallel non-determinism (thread scheduling) must NEVER leak into the folded state: two fresh
    // parallel replays of the identical chain must be bit-identical to each other.
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 5_000_000_000L);
    Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);
    byte[] poolId = fill(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);

    LedgerPoint snapshot = new LedgerPoint(100, hashFor(0));
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    // A longer chain so the parallel decode has real work: 40 certless spend-chain blocks + a reg.
    byte[] prevHash = hashFor(0);
    Transaction.Input spend = funding;
    db.addBlock(
        new ChainDb.Block(
            0,
            101,
            hashFor(1),
            prevHash,
            bareHeader(),
            conwayBlockWithTxs(
                poolRegBody(poolId, fill(32, 0x01)),
                bodyWithOutput(baseAddress(0x55), 200L),
                delegationBody(fill(28, 0x55), poolId))));
    prevHash = hashFor(1);
    for (int n = 1; n <= 40; n++) {
      byte[] out = conwayTxOut(enterpriseAddr(n % 7 + 2), 1_000_000L + n);
      byte[] body = txBody(List.of(spend), List.of(out));
      db.addBlock(
          new ChainDb.Block(
              n, 101L + n, hashFor(1L + n), prevHash, bareHeader(), conwayBlockWithTx(body)));
      spend = new Transaction.Input(ConwayTx.txId(body), 0);
      prevHash = hashFor(1L + n);
    }
    Transaction.Input tip = spend;

    Composite run1 = newComposite(dir.resolve("run1"), funding.txId(), fundingOut, snapshot);
    ParallelSettledReplay.rebuild(db, run1.sink(), snapshot);
    Composite run2 = newComposite(dir.resolve("run2"), funding.txId(), fundingOut, snapshot);
    ParallelSettledReplay.rebuild(db, run2.sink(), snapshot);
    db.close();

    assertEquals(
        run1.utxo().liveView().containsKey(tip),
        run2.utxo().liveView().containsKey(tip),
        "the final live output is deterministic across runs");
    assertTrue(run1.utxo().liveView().containsKey(tip), "the last spend-chain output is live");
    assertFalse(run1.utxo().liveView().containsKey(funding), "the base funding was spent");
    assertEquals(
        run1.tracker().liveDelegatedStake(poolHex),
        run2.tracker().liveDelegatedStake(poolHex),
        "σ is deterministic across parallel runs");
    assertEquals(
        run1.utxo().currentPoint().slot(),
        run2.utxo().currentPoint().slot(),
        "the applied point is deterministic across parallel runs");
    run1.close();
    run2.close();
  }

  // ── gate 3: an intra-batch spend dependency (block N+1 spends block N's output) ─────────────────

  @Test
  void intraBatchSpendDependencyIsAppliedInOrder(@TempDir Path dir) throws Exception {
    // The shard-boundary case: two consecutive blocks in the SAME parallel-decoded batch where the
    // second spends an output the first created. The decode is parallel but the APPLY is in chain
    // order, so the create must be visible to the later spend — the result must be identical to the
    // serial fold (create-then-spend nets to spent).
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 3_000_000_000L);
    Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);
    byte[] outA0 = conwayTxOut(enterpriseAddr(9), 1_000_000);
    byte[] bodyA = txBody(List.of(funding), List.of(outA0));
    Transaction.Input a0 = new Transaction.Input(ConwayTx.txId(bodyA), 0);
    byte[] outB0 = conwayTxOut(enterpriseAddr(10), 400_000);
    byte[] bodyB = txBody(List.of(a0), List.of(outB0)); // spends A0, created by the PREVIOUS block
    Transaction.Input b0 = new Transaction.Input(ConwayTx.txId(bodyB), 0);

    LedgerPoint snapshot = new LedgerPoint(100, hashFor(0));
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), conwayBlockWithTx(bodyA)));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), conwayBlockWithTx(bodyB)));

    Composite c = newComposite(dir.resolve("c"), funding.txId(), fundingOut, snapshot);
    long folded = ParallelSettledReplay.rebuild(db, c.sink(), snapshot);
    db.close();

    assertEquals(2L, folded, "both blocks folded");
    assertFalse(c.utxo().liveView().containsKey(funding), "funding spent by A (block 0)");
    assertFalse(
        c.utxo().liveView().containsKey(a0),
        "A0 spent by B — the intra-batch dependency: B (block 1) saw A's create applied first");
    assertTrue(c.utxo().liveView().containsKey(b0), "B0 is the sole live output");
    c.close();
  }

  // ── gate 4: an epoch-boundary crossing during the replay ───────────────────────────────────────

  @Test
  void epochBoundaryInReplayMatchesSerial(@TempDir Path dir) throws Exception {
    // The σ mark/set/go rotation fires inside the SERIAL apply (advanceEpochTo, in chain order), so
    // crossing a boundary during the parallel replay must land σ identical to the serial fold. Preview:
    // 86_400-slot epochs from genesis, so slot 86_500 is epoch 1.
    byte[] poolId = fill(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = fill(28, 0x55);
    byte[] regBlock =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(cred, poolId));
    byte[] plain = conwayBlockWithTxs();

    LedgerPoint snapshot = new LedgerPoint(100L, hashFor(0));
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), regBlock));
    db.addBlock(new ChainDb.Block(1, 86_500, hashFor(2), hashFor(1), bareHeader(), plain));

    LedgerStateTracker serial = seededTracker();
    SettledSinkReplay.rebuild(db, serial, snapshot);
    LedgerStateTracker parallel = seededTracker();
    ParallelSettledReplay.rebuild(db, parallel, snapshot);
    db.close();

    assertEquals(1L, serial.currentEpoch(), "serial crossed into epoch 1");
    assertEquals(
        serial.currentEpoch(), parallel.currentEpoch(), "parallel crosses the same boundary");
    assertEquals(
        serial.isPoolRegistered(poolHex),
        parallel.isPoolRegistered(poolHex),
        "pool registration survives the boundary identically");
    assertEquals(
        serial.liveDelegatedStake(poolHex),
        parallel.liveDelegatedStake(poolHex),
        "delegated σ across the epoch boundary matches the serial fold");
    // The frozen per-epoch distributions (mark/set/go) must be structurally identical across the two
    // paths. PoolDistribution/PoolStake implement value equality (Arrays.equals on the id/vrf hashes),
    // so Optional.equals is the byte-exact comparison — its default toString is NOT (byte[] renders as
    // an identity hash, which differs per object even for equal data).
    for (long e = 0; e <= 2; e++) {
      assertEquals(
          serial.poolDistributionForEpoch(e),
          parallel.poolDistributionForEpoch(e),
          "the frozen σ distribution for epoch " + e + " must match the serial fold");
    }
  }

  // ── gate 5: the PRODUCTION UTxO path (MultiForkUtxoSink) matches the serial fold ───────────────

  @Test
  void productionMultiForkUtxoSinkPathMatchesSerial(@TempDir Path dir) throws Exception {
    // The live producer's UTxO sink slot is a MultiForkUtxoSink (adoptHandle mode), not the
    // SnapshotUtxoLsm directly. Its applyDecoded override must be byte-identical to its serial
    // applyBlock — pinned here against the serial driver over the same chain.
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 4_000_000_000L);
    Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);
    byte[] outA0 = conwayTxOut(enterpriseAddr(9), 1_000_000);
    byte[] bodyA = txBody(List.of(funding), List.of(outA0));
    Transaction.Input a0 = new Transaction.Input(ConwayTx.txId(bodyA), 0);
    byte[] outB0 = conwayTxOut(enterpriseAddr(10), 400_000);
    byte[] bodyB = txBody(List.of(a0), List.of(outB0));
    Transaction.Input b0 = new Transaction.Input(ConwayTx.txId(bodyB), 0);

    LedgerPoint snapshot = new LedgerPoint(100, hashFor(0));
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), conwayBlockWithTx(bodyA)));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), conwayBlockWithTx(bodyB)));

    ForkView serial = newForkView(dir.resolve("mfs-serial"), funding.txId(), fundingOut, snapshot);
    SettledSinkReplay.rebuild(db, serial.sink(), snapshot);
    ForkView parallel = newForkView(dir.resolve("mfs-parallel"), funding.txId(), fundingOut, snapshot);
    ParallelSettledReplay.rebuild(db, parallel.sink(), snapshot);
    db.close();

    for (Transaction.Input in : List.of(funding, a0, b0)) {
      assertEquals(
          serial.view().liveView().containsKey(in),
          parallel.view().liveView().containsKey(in),
          "MultiForkUtxoSink UTxO liveness of " + in + " must match the serial fold");
    }
    assertTrue(parallel.view().liveView().containsKey(b0), "B0 live on the production path");
    assertFalse(parallel.view().liveView().containsKey(funding), "funding spent on the production path");
    serial.close();
    parallel.close();
  }

  // ── composite fixtures ─────────────────────────────────────────────────────────────────────────

  /** A composed core sink: the real off-heap UTxO (SnapshotUtxoLsm) + the σ tracker. */
  private record Composite(SnapshotUtxoLsm utxo, LedgerStateTracker tracker, BlockSink sink, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private static Composite newComposite(Path dir, byte[] fundTx, byte[] fundOut, LedgerPoint snapshot)
      throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(fundTx, 0, fundOut)).iterator());
    LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
    LedgerStateTracker tracker = new LedgerStateTracker();
    BlockSink sink = new CompositeBlockSink(List.of(utxo, tracker));
    return new Composite(utxo, tracker, sink, new AutoCloseable[] {overlay, base});
  }

  /** A MultiForkUtxoSink (the production UTxO path) over a SnapshotUtxoLsm query view. */
  private record ForkView(SnapshotUtxoLsm view, BlockSink sink, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private static ForkView newForkView(Path dir, byte[] fundTx, byte[] fundOut, LedgerPoint snapshot)
      throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(fundTx, 0, fundOut)).iterator());
    LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm view = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
    MultiForkUtxo forks = new MultiForkUtxo(view.settledBacking(), "main");
    MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", view, snapshot, 16, 8);
    return new ForkView(view, sink, new AutoCloseable[] {overlay, base});
  }

  /** A LedgerStateTracker seeded at epoch 0 with the preview schedule (86_400-slot epochs). */
  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // currentEpoch 0
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  // ── block/tx fixtures (shared with SettledSinkReplayTest) ──────────────────────────────────────

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(fill(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] conwayBlockWithTxs(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    return w.toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
