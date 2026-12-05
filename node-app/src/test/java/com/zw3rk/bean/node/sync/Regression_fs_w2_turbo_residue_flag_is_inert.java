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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.PraosParams;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-W2 (lode/plan/2026-10-07-fast-sync-node-default.md, section 6) — {@code BEAN_TURBO_RESIDUE=1}
 * must do nothing but log one WARNING until the re-founded stage lands.
 *
 * <p>The old path advanced the ChainDb and the LSM UTxO of a snapshot boot through {@link
 * ResidueLedgerStore}, bypassing the composed follow sink. Architect probes 1 and 2 proved two
 * wrong states after the follower's next block: the stake tracker never saw the span (probe 1), and
 * the multi-fork sink lost the span's spends (probe 2). Both are rebuilt here under the production
 * composition, {@code [MultiForkUtxoSink over the LSM, LedgerStateTracker]}, with hand-built
 * blocks. The fetch engine is replaced by an in-process stand-in that stores the hand-built settled
 * span, exactly as the real engine does with fetched blocks.
 *
 * <p>The follower resumes at the ChainDb tip (as {@code MultiPeerFollower.openFragment} does), so
 * the blocks it applies are those after that tip. When the flag is inert the ChainDb is empty and
 * the follower applies the whole span: the state then equals the conventional catch-up.
 */
final class Regression_fs_w2_turbo_residue_flag_is_inert {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final UnaryOperator<String> FLAG_ON = name -> "1";
  private static final UnaryOperator<String> FLAG_OFF = name -> null;
  private static final PraosParams PRAOS = new PraosParams(2160, Ratio.of(1, 20), 129_600L, 62);

  /** The scenario: a settled span [b1, b2, b3], then the follower's first block b4. */
  private static final class Scenario {
    final byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 9_489_000_000L);
    final Transaction.Input funding = new Transaction.Input(fill(32, 0xAA), 0);
    final byte[] poolId = fill(28, 0xAA);
    final byte[] cred = fill(28, 0x55);
    final Transaction.Input a0;
    final Transaction.Input b0;
    final Transaction.Input c0;
    final List<byte[]> span;
    final List<byte[]> all;
    final LedgerPoint snapshot = new LedgerPoint(100, SNAPSHOT_HASH);

    Scenario() {
      byte[] bodyA = txBody(List.of(funding), List.of(conwayTxOut(enterpriseAddr(9), 1_000_000)));
      a0 = new Transaction.Input(ConwayTx.txId(bodyA), 0);
      byte[] bodyB = txBody(List.of(a0), List.of(conwayTxOut(enterpriseAddr(10), 400_000)));
      b0 = new Transaction.Input(ConwayTx.txId(bodyB), 0);
      byte[] bodyC = txBody(List.of(b0), List.of(conwayTxOut(enterpriseAddr(11), 300_000)));
      c0 = new Transaction.Input(ConwayTx.txId(bodyC), 0);
      byte[] b1 =
          block(
              0,
              101,
              SNAPSHOT_HASH,
              poolRegBody(poolId, fill(32, 0x01)),
              bodyWithOutput(baseAddress(0x55), 100L),
              delegationBody(cred, poolId));
      byte[] b2 = block(1, 102, SyntheticConwayChain.hashOf(b1), bodyA);
      byte[] b3 = block(2, 103, SyntheticConwayChain.hashOf(b2), bodyB);
      byte[] b4 = block(3, 104, SyntheticConwayChain.hashOf(b3), bodyC);
      span = List.of(b1, b2, b3);
      all = List.of(b1, b2, b3, b4);
    }
  }

  /** The production composition: multi-fork UTxO sink over the LSM, then the stake tracker. */
  private record Composed(
      SnapshotUtxoLsm lsm, LedgerStateTracker tracker, BlockSink sink, AutoCloseable[] toClose) {

    static Composed open(Path dir, Scenario s) throws Exception {
      RawUtxoStore base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(new RawUtxoStore.Entry(s.funding.txId(), 0, s.fundingOut)).iterator());
      LsmUtxoStore overlay =
          LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, base, overlay, s.snapshot, 16, 8, null);
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      MultiForkUtxoSink utxoSink = new MultiForkUtxoSink(forks, "main", lsm, s.snapshot, 16, 8);
      LedgerStateTracker tracker = new LedgerStateTracker();
      return new Composed(
          lsm,
          tracker,
          new CompositeBlockSink(List.of(utxoSink, tracker)),
          new AutoCloseable[] {overlay, base});
    }

    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }

    /** UTxO liveness of the scenario's outputs, the pool registration and its delegated stake. */
    String observe(Scenario s) {
      String poolHex = HEX.formatHex(s.poolId);
      StringBuilder live = new StringBuilder();
      for (Transaction.Input in : List.of(s.funding, s.a0, s.b0, s.c0)) {
        live.append(lsm.liveView().containsKey(in) ? '1' : '0');
      }
      return "live(funding,a0,b0,c0)="
          + live
          + " poolRegistered="
          + tracker.isPoolRegistered(poolHex)
          + " delegatedStake="
          + tracker.liveDelegatedStake(poolHex);
    }
  }

  /** What the boot did to the node: the state the follower reaches, and the side effects. */
  private record Outcome(String state, int engineCalls, boolean chainDbEmpty, boolean checkpoint) {}

  /** The state a conventional catch-up reaches: every block through the composed sink. */
  private static String conventional(Path dir, Scenario s) throws Exception {
    Composed c = Composed.open(dir.resolve("conventional"), s);
    for (byte[] b : s.all) {
      c.sink().applyBlock(pointOf(b), b);
    }
    String state = c.observe(s);
    c.close();
    return state;
  }

  /**
   * Boot with the flag as given and the stand-in engine, then act as the follower: apply, through
   * the composed sink, every block after the ChainDb tip.
   */
  private static Outcome bootThenFollow(Path dir, Scenario s, UnaryOperator<String> env)
      throws Exception {
    Composed c = Composed.open(dir.resolve("boot"), s);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    AtomicInteger engineCalls = new AtomicInteger();
    Path dbDir = Files.createDirectories(dir.resolve("db"));
    TurboResidueBoot.CatchUpEngine engine =
        (cfg, store, snapshotPoint) -> {
          engineCalls.incrementAndGet();
          // The real engine fetches the settled span and hands it to the store; so does this.
          ResidueLedgerStore residue = (ResidueLedgerStore) store;
          residue.applyAndStore(s.span);
          return new TurboResidueCatchUp.Result(true, 0, 2, s.span.size());
        };
    TurboResidueBoot.maybeRunMultiPeer(
        List.of("127.0.0.1:1"),
        764824073L,
        "mainnet",
        new byte[] {1},
        Point.at(100, SNAPSHOT_HASH),
        PRAOS,
        chainDb,
        dbDir,
        c.lsm(),
        env,
        engine);
    long tipSlot = chainDb.tip().map(t -> t.slotNo()).orElse(0L);
    boolean empty = chainDb.tip().isEmpty();
    chainDb.close();
    // The follower resumes at the ChainDb tip: it applies the blocks after it.
    for (byte[] b : s.all) {
      if (slotOfBlock(b) > tipSlot) {
        c.sink().applyBlock(pointOf(b), b);
      }
    }
    String state = c.observe(s);
    c.close();
    return new Outcome(
        state, engineCalls.get(), empty, Files.exists(PraosNonceCheckpoint.defaultPath(dbDir)));
  }

  @Test
  void flagOnLeavesTheStakeStateOfTheConventionalCatchUp(@TempDir Path dir) throws Exception {
    // Probe 1: the stake tracker must see the settled span.
    Scenario s = new Scenario();
    String expected = conventional(dir, s);
    Outcome o = bootThenFollow(dir, s, FLAG_ON);
    assertEquals(expected, o.state(), "state after boot with the flag, then the follower");
  }

  @Test
  void flagOnLeavesTheUtxoViewOfTheConventionalCatchUp(@TempDir Path dir) throws Exception {
    // Probe 2: an output spent inside the span must not read live again under the multi-fork sink.
    Scenario s = new Scenario();
    String expected = conventional(dir, s);
    Outcome o = bootThenFollow(dir, s, FLAG_ON);
    assertTrue(expected.startsWith("live(funding,a0,b0,c0)=0001"), expected);
    assertEquals(
        expected.substring(0, expected.indexOf(' ')),
        o.state().substring(0, o.state().indexOf(' ')),
        "UTxO liveness after boot with the flag, then the follower");
  }

  @Test
  void flagOnNeverRunsTheEngineStoresNothingAndWritesNoCheckpoint(@TempDir Path dir)
      throws Exception {
    Outcome o = bootThenFollow(dir, new Scenario(), FLAG_ON);
    assertEquals(0, o.engineCalls(), "the fetch engine must not run");
    assertTrue(o.chainDbEmpty(), "the ChainDb must stay untouched");
    // Structural, not a witness: the boot passes unloadable snapshot state, so the old path
    // aborted before any write. The property holds because no production caller of
    // TurboResidueNonceCheckpoint.writeAtHandoff remains; the engine-not-run assertion above
    // covers the multi-peer path.
    assertFalse(o.checkpoint(), "no nonce checkpoint may be written");
  }

  @Test
  void flagOffRunsNothingEither(@TempDir Path dir) throws Exception {
    Scenario s = new Scenario();
    Outcome o = bootThenFollow(dir, s, FLAG_OFF);
    assertEquals(0, o.engineCalls());
    assertEquals(conventional(dir, s), o.state());
    assertEquals("", stderrOf(() -> bootOnly(dir, FLAG_OFF)), "no warning without the flag");
  }

  @Test
  void flagOnLogsOneWarningOnTheMultiPeerPathAndSaysItIsIgnored(@TempDir Path dir) {
    String multi = stderrOf(() -> bootOnly(dir, FLAG_ON));
    assertEquals(1, count(multi, "BEAN_TURBO_RESIDUE"), "one warning, multi-peer path:\n" + multi);
    assertTrue(multi.contains("ignored"), multi);
  }

  @Test
  void flagOnLogsOneWarningOnTheSinglePeerPathAndSaysItIsIgnored() {
    String single = stderrOf(() -> bootOnlySingle(FLAG_ON));
    assertEquals(
        1, count(single, "BEAN_TURBO_RESIDUE"), "one warning, single-peer path:\n" + single);
    assertTrue(single.contains("ignored"), single);
  }

  /**
   * The multi-peer boot call with nothing behind it: no snapshot UTxO, an engine that must not run.
   */
  private static void bootOnly(Path dir, UnaryOperator<String> env) {
    TurboResidueBoot.maybeRunMultiPeer(
        List.of("127.0.0.1:1"),
        764824073L,
        "mainnet",
        new byte[] {1},
        Point.at(100, SNAPSHOT_HASH),
        PRAOS,
        null,
        dir,
        null,
        env,
        (cfg, store, p) -> {
          throw new AssertionError("the fetch engine must not run");
        });
  }

  private static void bootOnlySingle(UnaryOperator<String> env) {
    TurboResidueBoot.maybeRunSinglePeer(
        true,
        "127.0.0.1",
        1,
        764824073L,
        new byte[] {1},
        Point.at(100, SNAPSHOT_HASH),
        2160,
        null,
        null,
        null,
        env,
        (cfg, store, p) -> {
          throw new AssertionError("the fetch engine must not run");
        });
  }

  private static int count(String text, String what) {
    int n = 0;
    for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) {
      n++;
    }
    return n;
  }

  private static String stderrOf(Runnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }

  private static long slotOfBlock(byte[] b) {
    return pointOf(b).slot();
  }

  // ── fixtures (copied from ParallelSettledReplayTest; linked headers from SyntheticConwayChain)
  // ──

  private static LedgerPoint pointOf(byte[] eraTaggedBlock) {
    return new LedgerPoint(slotOf(eraTaggedBlock), SyntheticConwayChain.hashOf(eraTaggedBlock));
  }

  private static long slotOf(byte[] eraTaggedBlock) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    r.readArrayHeader();
    byte[] hdr = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint.fromSegwitHeader(arm, hdr)
        .slot();
  }

  private static byte[] block(long blockNo, long slot, byte[] prevHash, byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(
                SyntheticConwayChain.header(
                    blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3))
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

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
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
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
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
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

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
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
}
