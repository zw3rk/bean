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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * F6: the boot replay drivers ({@link SettledSinkReplay}, {@link ParallelSettledReplay}) fold every
 * stored block that follows the resume point <em>in chain order</em>, including the one block that
 * can share the resume point's slot: the main block after a Byron epoch-boundary block (EBB).
 *
 * <p>The rule. In the Byron chain rule an EBB is a transition of its own: it leaves the last slot
 * unchanged and moves only the previous-hash, and the main block after it is the next transition,
 * which folds that block's body (cardano-ledger a8202cd7f3
 * eras/byron/chain/executable-spec/src/Byron/Spec/Chain/STS/Rule/Chain.hs:137-142 {@code isEBBRule}
 * returns {@code sLast} unchanged, :144-167 {@code notEBBRule} folds BBODY and sets {@code bSlot
 * b}; the implementation eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:276-297
 * {@code updateChainBoundary} updates only {@code cvsPreviousHash}, :557-559 {@code updateBlock}
 * sets {@code cvsLastSlot} and {@code cvsUtxo}). Both files read the same at
 * cardano-ledger-conway-1.22.1.0. The two blocks share a slot because the header rule lets the
 * (EBB, main) transition alone reuse it (ouroboros-consensus Byron/Ledger/HeaderValidation.hs:48-52
 * {@code minimumNextSlotNo}). So the successor is <em>after</em> the EBB although its slot is not
 * greater, and a resume from the EBB must still fold it.
 *
 * <p>The identities are mainnet's epoch-1 boundary, read from the secondary index of mainnet
 * immutable chunk 00001 (EBB {@code 1941d944…} for epoch 1, then main block {@code 9b01d070…} at
 * slot 21600, then {@code 84ba3d3e…} at 21601; the last block of chunk 00000 is {@code 3bd04916…}
 * at 21599). The block bodies are hand-built: a Byron body here is only its {@code cardanoBlock}
 * arm, which is all any sink reads of a Byron block.
 */
final class SettledReplayByronSuccessorTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;

  private static final long EPOCH1_START = 21_600L;

  /** The last main block of mainnet epoch 0, slot 21599. */
  private static final byte[] PRE =
      HEX.parseHex("3bd04916b6bc2ad849d519cfae4ffe3b1a1660c098dbcd3e884073dd54bc8911");

  /** Mainnet's epoch-1 boundary block, slot 21600. */
  private static final byte[] EBB =
      HEX.parseHex("1941d944df546dea699791c318aeb9cc63b94e4cdb133d79856cda35bf7ecbb1");

  /** The first main block of epoch 1: the EBB's successor, at the SAME slot 21600. */
  private static final byte[] SUCC =
      HEX.parseHex("9b01d07036df8705bc0454bb9c3c1c0df5e626f4753b74250898e3278cfb8eaa");

  /** The next main block, slot 21601. */
  private static final byte[] NEXT =
      HEX.parseHex("84ba3d3e3dac8f574db187074e29605c2512ce65d5022f5e7d07e52620f498b0");

  /** One of the two boot replay drivers. */
  @FunctionalInterface
  private interface Driver {
    long rebuild(ChainDb db, BlockSink sink, LedgerPoint resumeFrom);
  }

  private static final Driver SERIAL = SettledSinkReplay::rebuild;
  private static final Driver PARALLEL = ParallelSettledReplay::rebuild;

  /** A sink that records every block the driver hands it, with no guard of its own. */
  private static final class DeliveredSink implements BlockSink {
    final List<LedgerPoint> delivered = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      delivered.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw new AssertionError("the boot replay never rolls back");
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delivered.isEmpty()
          ? Optional.empty()
          : Optional.of(delivered.get(delivered.size() - 1));
    }
  }

  // ---- the failing case: a resume from the EBB must fold its same-slot successor ----------------

  @Test
  void serialReplayFoldsTheSuccessorThatSharesTheEbbResumeSlot(@TempDir Path dir) {
    assertResumeFromEbbFoldsTheSuccessor(SERIAL, dir);
  }

  @Test
  void parallelReplayFoldsTheSuccessorThatSharesTheEbbResumeSlot(@TempDir Path dir) {
    assertResumeFromEbbFoldsTheSuccessor(PARALLEL, dir);
  }

  private static void assertResumeFromEbbFoldsTheSuccessor(Driver driver, Path dir) {
    try (ChainDb db = byronBoundaryStore(dir)) {
      DeliveredSink sink = new DeliveredSink();

      long folded = driver.rebuild(db, sink, new LedgerPoint(EPOCH1_START, EBB));

      assertEquals(
          List.of(name(EPOCH1_START, SUCC), name(EPOCH1_START + 1, NEXT)),
          names(sink.delivered),
          "a resume from the EBB folds the main block after it, although that block shares the"
              + " EBB's slot, then the rest of the chain");
      assertEquals(2L, folded, "both blocks after the EBB are folded");
    }
  }

  // ---- the valid neighbours: what precedes the resume point, and the resume point itself, stay
  // out

  @Test
  void aResumeFromTheSuccessorSkipsTheEbbBeforeItAndItself(@TempDir Path dir) {
    // The resume point is the main block after the EBB. The EBB shares its slot but PRECEDES it, so
    // neither the EBB nor the resume point itself is folded again; only the later block is.
    for (Driver driver : List.of(SERIAL, PARALLEL)) {
      try (ChainDb db = byronBoundaryStore(dir.resolve(driver == SERIAL ? "serial" : "parallel"))) {
        DeliveredSink sink = new DeliveredSink();

        long folded = driver.rebuild(db, sink, new LedgerPoint(EPOCH1_START, SUCC));

        assertEquals(List.of(name(EPOCH1_START + 1, NEXT)), names(sink.delivered));
        assertEquals(1L, folded);
      }
    }
  }

  @Test
  void aResumeFromAnOrdinaryStoredBlockFoldsEverythingAfterIt(@TempDir Path dir) {
    // The resume point is the last block before the boundary: it is skipped, and the EBB, its
    // successor and the next block follow it in chain order.
    for (Driver driver : List.of(SERIAL, PARALLEL)) {
      try (ChainDb db = byronBoundaryStore(dir.resolve(driver == SERIAL ? "serial" : "parallel"))) {
        DeliveredSink sink = new DeliveredSink();

        long folded = driver.rebuild(db, sink, new LedgerPoint(EPOCH1_START - 1, PRE));

        assertEquals(
            List.of(
                name(EPOCH1_START, EBB), name(EPOCH1_START, SUCC), name(EPOCH1_START + 1, NEXT)),
            names(sink.delivered));
        assertEquals(3L, folded);
      }
    }
  }

  @Test
  void aResumePointOutsideTheStoreStillSkipsEveryBlockAtOrBelowItsSlot(@TempDir Path dir) {
    // A snapshot base that is not a stored block (the store holds an older residue): the walk never
    // meets it, so it keeps skipping by slot. Both blocks at the base's slot stay out, as before.
    byte[] unstored = new byte[32];
    Arrays.fill(unstored, (byte) 0x5A);
    for (Driver driver : List.of(SERIAL, PARALLEL)) {
      try (ChainDb db = byronBoundaryStore(dir.resolve(driver == SERIAL ? "serial" : "parallel"))) {
        DeliveredSink sink = new DeliveredSink();

        long folded = driver.rebuild(db, sink, new LedgerPoint(EPOCH1_START, unstored));

        assertEquals(List.of(name(EPOCH1_START + 1, NEXT)), names(sink.delivered));
        assertEquals(1L, folded);
      }
    }
  }

  // ---- the production sinks accept the successor the drivers now hand them
  // -----------------------

  @Test
  void theUtxoAndSigmaSinksTakeTheByronSuccessorAndFoldTheBlockAfterIt(@TempDir Path dir)
      throws Exception {
    // SnapshotUtxoLsm and LedgerStateTracker fold Conway and Dijkstra blocks only and return before
    // their per-point guards on any other era, so the Byron successor reaching them is a no-op and
    // never trips the same-slot check; the replay goes on to fold the block after it.
    byte[] out = conwayTxOut(enterpriseAddr(9), 1_000_000L);
    byte[] body = txBody(List.of(out));
    Transaction.Input created = new Transaction.Input(ConwayTx.txId(body), 0);
    byte[] conway = conwayBlockWithTx(body);
    LedgerPoint ebb = new LedgerPoint(EPOCH1_START, EBB);
    LedgerPoint tip = new LedgerPoint(EPOCH1_START + 1, NEXT);

    for (Driver driver : List.of(SERIAL, PARALLEL)) {
      Path at = dir.resolve(driver == SERIAL ? "serial" : "parallel");
      ImmutableDb immutable = new ImmutableDb(at.resolve("immutable"));
      immutable.append(0, EPOCH1_START, EBB, new byte[0], byronBody(0));
      immutable.append(1, EPOCH1_START, SUCC, new byte[0], byronBody(1));
      immutable.append(2, EPOCH1_START + 1, NEXT, new byte[0], conway);
      try (ChainDb db = new ChainDb(immutable, 2160);
          RawUtxoStore base =
              RawUtxoStore.build(
                  at.resolve("base"),
                  List.of(new RawUtxoStore.Entry(fill(32, 0xAA), 0, out)).iterator());
          LsmUtxoStore overlay =
              LsmUtxoStore.create(at.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
        SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, NET, base, overlay, ebb, 16, 8, null);
        assertEquals(2L, driver.rebuild(db, utxo, ebb), "UTxO: the successor and the block after");
        assertTrue(utxo.liveView().containsKey(created), "the block after the successor folded");
        assertEquals(tip, utxo.currentPoint());

        LedgerStateTracker sigma = new LedgerStateTracker();
        assertEquals(2L, driver.rebuild(db, sigma, ebb), "σ: the successor and the block after");
        assertEquals(Optional.of(tip), sigma.appliedPoint());
      }
    }
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /**
   * A settled store over mainnet's epoch-1 boundary: {@code PRE@21599, EBB@21600, SUCC@21600,
   * NEXT@21601}. Appended straight to the {@link ImmutableDb}, where an EBB pair lives (its scan
   * admits exactly one repeated slot, the EBB and its successor).
   */
  private static ChainDb byronBoundaryStore(Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    immutable.append(0, EPOCH1_START - 1, PRE, new byte[0], byronBody(1));
    immutable.append(1, EPOCH1_START, EBB, new byte[0], byronBody(0));
    immutable.append(2, EPOCH1_START, SUCC, new byte[0], byronBody(1));
    immutable.append(3, EPOCH1_START + 1, NEXT, new byte[0], byronBody(1));
    return new ChainDb(immutable, 2160);
  }

  /** A Byron {@code cardanoBlock} arm: {@code [0, ebb]} (boundary) or {@code [1, main]}. */
  private static byte[] byronBody(int arm) {
    return new CborWriter().writeArrayHeader(2).writeUInt(arm).writeArrayHeader(0).toByteArray();
  }

  private static String name(long slot, byte[] hash) {
    return slot + ":" + HEX.formatHex(hash, 0, 4);
  }

  private static List<String> names(List<LedgerPoint> points) {
    return points.stream().map(p -> name(p.slot(), p.hash())).toList();
  }

  /** A raw Conway block [7, [header, [tx_body], [{}], {}, []]] carrying one transaction. */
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

  /** transaction_body { 0: [], 1: outs, 2: fee } — creates {@code outs}, spends nothing. */
  private static byte[] txBody(List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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
