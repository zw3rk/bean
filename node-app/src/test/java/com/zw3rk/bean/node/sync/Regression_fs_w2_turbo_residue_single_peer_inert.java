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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-W2 and DEFECTS.md D1: with {@code BEAN_TURBO_RESIDUE=1} the single-peer path must not run the
 * fetch engine. On the parent it did: with a real LSM UTxO, ChainDb and HeaderMonitor the engine
 * stored a span through {@link ResidueLedgerStore}, the HeaderMonitor folded the span's nonces
 * before the store could refuse (ResidueLedgerStore, D1), the ChainDb tip moved and the LSM point
 * left the snapshot. With the flag inert none of that happens and one WARNING is logged.
 */
final class Regression_fs_w2_turbo_residue_single_peer_inert {

  private static final byte[] SNAP = SyntheticConwayChain.filled(32, 0xB0);
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static HeaderMonitor monitor() {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(fill(32, 0x0E)),
            Nonce.NEUTRAL,
            new Nonce(fill(32, 0x0C)),
            Nonce.NEUTRAL,
            new Nonce(fill(32, 0x0B)));
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }

  @Test
  void flagOnRunsNoEngineAndMovesNoStoreOnTheSinglePeerPath(@TempDir Path dir) throws Exception {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    byte[] out =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(5_000_000L)
            .toByteArray();
    LedgerPoint snapshot = new LedgerPoint(100, SNAP);
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(fill(32, 0xAA), 0, out)).iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, base, overlay, snapshot, 16, 8, null);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 432);
    byte[] b1 = SyntheticConwayChain.block(0, 101, SNAP, 0x30, ISSUER, 3);
    byte[] b2 =
        SyntheticConwayChain.block(1, 102, SyntheticConwayChain.hashOf(b1), 0x31, ISSUER, 3);
    AtomicInteger engineCalls = new AtomicInteger();
    HeaderMonitor mon = monitor();
    TurboResidueBoot.CatchUpEngine engine =
        (cfg, store, p) -> {
          engineCalls.incrementAndGet();
          ((ResidueLedgerStore) store).applyAndStore(List.of(b1, b2));
          return new TurboResidueCatchUp.Result(true, 0, 1, 2);
        };
    String err =
        stderrOf(
            () ->
                TurboResidueBoot.maybeRunSinglePeer(
                    true,
                    "127.0.0.1",
                    1,
                    2L,
                    new byte[] {1},
                    Point.at(100, SNAP),
                    432,
                    chainDb,
                    lsm,
                    mon,
                    name -> "1",
                    engine));
    boolean empty = chainDb.tip().isEmpty();
    long checked = mon.checkedCount();
    long lsmSlot = lsm.currentPoint().slot();
    chainDb.close();
    overlay.close();
    base.close();
    assertEquals(0, engineCalls.get(), "single-peer: the fetch engine must not run");
    assertTrue(empty, "single-peer: the ChainDb must stay untouched");
    assertEquals(100L, lsmSlot, "single-peer: the LSM UTxO must stay at the snapshot point");
    assertEquals(0, checked, "single-peer: the HeaderMonitor must fold nothing");
    assertEquals(1, count(err, "BEAN_TURBO_RESIDUE"), "single-peer: one warning:\n" + err);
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
}
