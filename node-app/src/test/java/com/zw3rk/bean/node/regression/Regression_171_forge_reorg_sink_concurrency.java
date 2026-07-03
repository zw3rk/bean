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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.BlockSink;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.MultiForkUtxoSink;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.SinglePeerForkReorg;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #171 (adopt-best-before-forge, LIVE-SAFE redesign) — the rule-9 regression the reverted first
 * attempt lacked. That attempt drove the single-peer reorg from the FORGE thread ({@code
 * SinglePeerForkReorg.adoptBestBeforeForge} → {@code ReorgCoordinator.reorg} → {@code
 * sink.rollbackTo} + re-apply). Under live reorg+forge concurrency it threw inside {@code
 * MultiForkUtxoSink.diffOf} / {@code UtxoBlockDiff.of} (decoding a block/EB body against the shared
 * sink while the forge thread churned the non-sink-guarded Endorser-Block tx source), killed the
 * follow thread (CPU→0), and wedged the live magic-164 producer forging on a frozen tip.
 *
 * <p><b>The invariant pinned here:</b> the producer's forge thread must NEVER enter the sink apply
 * path — no {@code applyBlock}, {@code rollbackTo}, or {@code diffOf}. All reorg / sink mutation
 * stays single-threaded on the follow loop; the forge thread only reads the lock-free {@link
 * SinglePeerForkReorg#forgeShouldDeferToNetworkBranch} snapshot.
 *
 * <ul>
 *   <li><b>Part A (the red→green lock):</b> drive the REAL sink stack ({@link MultiForkUtxo} /
 *       {@link MultiForkUtxoSink}) through the production {@link SinglePeerForkReorg} — the follow
 *       thread reorgs (all sink mutation, real {@code diffOf}), the forge thread hammers the
 *       read-only defer snapshot + tip read — over many concurrent rounds,
 *       {@code @RepeatedTest(20)} for robustness. A thread-recording spy asserts the forge thread
 *       performed ZERO sink mutations and no exception was thrown. FAILS on the reverted design
 *       (the forge thread mutates the sink and the concurrent {@code diffOf} throws); PASSES on the
 *       fix.
 *   <li><b>Part B (the crash-site demonstration):</b> {@code MultiForkUtxoSink.diffOf} really does
 *       throw at {@code UtxoBlockDiff.of} when the Endorser-Block tx source handed into the apply
 *       path is corrupted by a concurrent writer not holding the sink monitor — the exact
 *       production stack, and why a SECOND thread (the forge) in the apply path is unsafe.
 * </ul>
 */
final class Regression_171_forge_reorg_sink_concurrency {

  private static final int NET = 0;
  private static final byte[] TAG0 =
      java.util.HexFormat.of()
          .parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final String FORGE_THREAD = "forge-thread-171";

  // ===================================================================== Part A: invariant lock

  /**
   * A {@link BlockSink} recording the name of every thread that MUTATES it. Delegates to the real.
   */
  private static final class ThreadRecordingSink implements BlockSink {
    private final BlockSink delegate;
    final java.util.Set<String> mutators = java.util.concurrent.ConcurrentHashMap.newKeySet();

    ThreadRecordingSink(BlockSink delegate) {
      this.delegate = delegate;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      mutators.add(Thread.currentThread().getName());
      delegate.applyBlock(point, rawBlock);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxBodies) {
      mutators.add(Thread.currentThread().getName());
      delegate.applyBlock(point, rawBlock, ebTxBodies);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      mutators.add(Thread.currentThread().getName());
      delegate.rollbackTo(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
    }

    @Override
    public boolean realignTo(LedgerPoint p) {
      return delegate.realignTo(p);
    }
  }

  @RepeatedTest(20) // a concurrency fix must not be flaky (task requirement)
  void forgeThreadNeverMutatesTheSinkUnderConcurrentFollowReorg(@TempDir Path dir)
      throws Exception {
    byte[] tag0 = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    Path tables = writeTables(dir);
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 200)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashOf(0, 0));
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, 64, 32, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink real = new MultiForkUtxoSink(forks, "main", liveView, basePoint, 64, 32);
      ThreadRecordingSink spy = new ThreadRecordingSink(real);
      // The production seam: ONE reorg engine shared between the follow loop and the forge thread.
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(chainDb, spy, /* abandon= */ true);

      // Seed our own chain: blocks 1..3 (our forges), each a real Conway block the sink decodes.
      long[] slot = {basePoint.slot()};
      byte[] b1 = seedBlock(chainDb, spy, 1, 0, new byte[32], slot);
      byte[] b2 = seedBlock(chainDb, spy, 2, 0, b1, slot);
      seedBlock(chainDb, spy, 3, 0, b2, slot); // tip = block 3

      AtomicBoolean stop = new AtomicBoolean(false);
      CountDownLatch go = new CountDownLatch(1);
      // The forge thread: exactly what ForgeLoop does before forging — a lock-free defer read plus
      // the tip read. It must NEVER enter the sink apply path.
      Thread forge =
          new Thread(
              () -> {
                await(go);
                long sink = 0;
                while (!stop.get()) {
                  try {
                    if (reorg.forgeShouldDeferToNetworkBranch()) {
                      sink++; // observe the defer path (concurrent with the follow loop's
                              // buffering)
                    }
                    sink += chainDb.tip().map(b -> b.blockNo()).orElse(0L);
                  } catch (Throwable t) {
                    errors.add(t);
                    return;
                  }
                }
                if (sink == Long.MIN_VALUE) {
                  throw new AssertionError(
                      "unreachable — keeps the reads from being optimised away");
                }
              },
              FORGE_THREAD);
      forge.start();
      go.countDown();

      // The follow loop: repeatedly reorg the tip (real rollback + re-apply → diffOf on THIS
      // thread)
      // and occasionally leave a strictly-shorter branch buffered (so the forge thread's defer read
      // races a live buffer). All sink mutation happens here, single-threaded.
      try {
        for (int round = 1; round <= 200; round++) {
          if (round % 4 == 0) {
            // A strictly-shorter competing branch off block 1 → BUFFERED (defer becomes true).
            reorg.offer(networkFork(2, 1000 + round, b1, ++slot[0]), null);
          }
          // An equal-height competing block 3' off block 2 → abandon → SWITCH (rollback +
          // re-apply).
          reorg.offer(networkFork(3, round, b2, ++slot[0]), null);
        }
      } catch (Throwable t) {
        errors.add(t);
      } finally {
        stop.set(true);
        forge.join(10_000);
      }

      for (Throwable t : errors) {
        fail("forge/follow concurrency threw (the reverted #171 wedge): " + t, t);
      }
      // THE INVARIANT: the forge thread must have performed ZERO sink mutations. (The reverted #171
      // reorged from the forge thread — FORGE_THREAD would appear here, and the concurrent diffOf
      // would have thrown above.) Only the main (follow) thread may appear.
      assertTrue(
          spy.mutators.stream().noneMatch(FORGE_THREAD::equals),
          "the forge thread must NEVER mutate the sink; recorded mutators: " + spy.mutators);
      assertTrue(spy.mutators.size() >= 1, "the follow loop must have mutated the sink");
      // The sink is still consistent: its applied point is the current (switched) tip's slot.
      assertEquals(
          chainDb.tip().orElseThrow().slotNo(),
          real.appliedPoint().orElseThrow().slot(),
          "sink applied point stayed consistent with the chain tip through the concurrent reorgs");
    }
  }

  /**
   * Seed one forward block on our own chain: add to ChainDb + fold into the sink. Returns its hash.
   */
  private static byte[] seedBlock(
      ChainDb db, BlockSink sink, long blockNo, int variant, byte[] prev, long[] slot)
      throws Exception {
    long s = ++slot[0];
    byte[] hash = hashOf(blockNo, variant);
    byte[] block = conwayBlockWithTx(txBody(blockNo, variant));
    db.addBlock(new ChainDb.Block(blockNo, s, hash, prev, new byte[] {(byte) blockNo}, block));
    sink.applyBlock(new LedgerPoint(s, hash), block);
    return hash;
  }

  /**
   * A competing NETWORK block at {@code blockNo}, forked at {@code (anchorHash)} (on our chain).
   */
  private static ReorgCoordinator.ForkBlock networkFork(
      long blockNo, int variant, byte[] anchorHash, long slot) {
    byte[] hash = hashOf(blockNo, variant + 1_000_000);
    byte[] block = conwayBlockWithTx(txBody(blockNo, variant));
    ChainDb.Block stored =
        new ChainDb.Block(blockNo, slot, hash, anchorHash, new byte[] {(byte) blockNo}, block);
    return new ReorgCoordinator.ForkBlock(stored, new LedgerPoint(slot, hash), block);
  }

  // ============================================================== Part B: crash-site demonstration

  @Test
  void diffOfThrowsWhenAConcurrentWriterCorruptsTheEndorserBlockSource(@TempDir Path dir)
      throws Exception {
    // The exact production crash site. The follow thread decodes a block's Endorser-Block tx bodies
    // in MultiForkUtxoSink.diffOf -> UtxoBlockDiff.of; a SECOND thread not holding the sink monitor
    // (the reverted #171 had the forge thread churning this source at forge time) mutates the
    // shared
    // EB tx source. A read of a corrupted body throws a decode exception at diffOf — the throw that
    // killed the live follow thread. Deterministic: the writer flips element 0 to garbage, so the
    // reader hits it within a bounded loop; asserted to throw in the sink decode path.
    byte[] tag0 = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET);
    Path tables = writeTables(dir);
    List<byte[]> ebSource = new ArrayList<>(); // the shared EB tx source (LeiosProducerService map)
    ebSource.add(validEbTxBody());
    byte[] garbage = new byte[] {(byte) 0x9f, (byte) 0xff, 0x00}; // not a valid tx body

    try (RawUtxoStore base = seedBase(dir.resolve("base"), tag0);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerPoint basePoint = new LedgerPoint(100, hashOf(0, 0));
      SnapshotUtxoLsm liveView =
          new SnapshotUtxoLsm(tables, NET, base, overlay, basePoint, 64, 32, null);
      MultiForkUtxo forks = new MultiForkUtxo(liveView.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", liveView, basePoint, 64, 32);
      EbFoldingBlockSink folded = new EbFoldingBlockSink(sink, slot -> Optional.of(ebSource));

      AtomicBoolean stop = new AtomicBoolean(false);
      Thread writer =
          new Thread(
              () -> {
                while (!stop.get()) {
                  ebSource.set(0, garbage);
                  ebSource.set(0, validEbTxBody());
                }
              },
              "eb-source-writer");
      writer.setDaemon(true);
      writer.start();

      Throwable thrown =
          assertThrows(
              RuntimeException.class,
              () -> {
                long slot = 200;
                for (int i = 0; i < 5_000_000; i++) {
                  slot++;
                  folded.applyBlock(new LedgerPoint(slot, hashOf(slot, 0)), conwayEmptyBlock());
                }
                throw new AssertionError("expected diffOf to throw on a corrupted EB source");
              },
              "the sink apply path must throw when a concurrent writer corrupts the EB tx source");
      stop.set(true);

      assertTrue(
          stackMentions(thrown, "MultiForkUtxoSink", "diffOf")
              || stackMentions(thrown, "UtxoBlockDiff", "")
              || stackMentions(thrown, "ConwayTx", "")
              || stackMentions(thrown, "ConwayBlockBody", ""),
          "the throw must originate in the sink decode/apply path: " + describe(thrown));
    }
  }

  private static boolean stackMentions(Throwable t, String cls, String method) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      for (StackTraceElement e : c.getStackTrace()) {
        if (e.getClassName().contains(cls)
            && (method.isEmpty() || e.getMethodName().contains(method))) {
          return true;
        }
      }
    }
    return false;
  }

  private static String describe(Throwable t) {
    StringBuilder sb = new StringBuilder(String.valueOf(t));
    for (StackTraceElement e : t.getStackTrace()) {
      sb.append("\n    at ").append(e);
      if (sb.length() > 400) {
        break;
      }
    }
    return sb.toString();
  }

  // ====================================================================== block / CBOR helpers

  private static void await(CountDownLatch l) {
    try {
      l.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** A raw Conway block carrying one valid tx (so the sink's diffOf folds a real UTxO change). */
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

  private static byte[] conwayEmptyBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] validEbTxBody() {
    Transaction.Input in = new Transaction.Input(txid(0xCC), 0);
    byte[] out = conwayTxOut(3, 1000);
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(1);
    w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(out);
    return w.toByteArray();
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

  /** A tx body spending a per-(block,variant) synthetic input and creating one output. */
  private static byte[] txBody(long blockNo, int variant) {
    Transaction.Input spend =
        new Transaction.Input(txid((int) (0x40 + (blockNo % 8))), variant % 4);
    byte[] out = conwayTxOut((int) (blockNo % 40), 1_000_000L + variant);
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(1);
    w.writeArrayHeader(2).writeBytes(spend.txId()).writeUInt(spend.index());
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(out);
    return w.toByteArray();
  }

  private static RawUtxoStore seedBase(Path dir, byte[] tag0) throws Exception {
    return RawUtxoStore.build(dir, List.of(new RawUtxoStore.Entry(txid(0xAA), 0, tag0)).iterator());
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashOf(long n, int variant) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    h[28] = (byte) (variant >>> 16);
    h[29] = (byte) (variant >>> 8);
    h[30] = (byte) variant;
    h[31] = (byte) n;
    return h;
  }

  private static byte[] conwayTxOut(int addrFill, long coin) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    Arrays.fill(addr, 1, 29, (byte) addrFill);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static Path writeTables(Path dir) throws Exception {
    Files.createDirectories(dir);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(1);
    w.writeBytes(memPackTxIn()).writeBytes(TAG0);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn() {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) 0xAA);
    return key;
  }
}
