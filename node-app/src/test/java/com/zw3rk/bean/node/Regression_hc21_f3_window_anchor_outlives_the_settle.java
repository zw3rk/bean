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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.UtxoPin;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.PastPointResolver;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 F3 (HARDEN review 2026-11-21): the UTxO settle ({@code MultiForkUtxoSink.persistUpTo}, the
 * 60 s {@code overlay-checkpoint} task) is bounded by the chain store's durable tip, i.e. its tip
 * minus k. The chain store leads the sinks during every adoption (the block is stored first), and
 * by many blocks in catch-up, so a settle could fold the UTxO past the window's anchor (the
 * (k+1)-th newest ledger point) and drop its handle. {@code ImmutableTip} then failed (after F4:
 * refused {@code PointTooOld}; before it, a closed connection). Upstream never fails it.
 *
 * <p>Fix: with past points served or shadowed, {@link PastPointWiring} has the sink keep its newest
 * k+2 points unsettled (the UTxO applies a block before the ledger commits it, so its tip leads the
 * ledger's by at most one), and the anchor's handle outlives every settle. With both off the settle
 * is master's.
 */
final class Regression_hc21_f3_window_anchor_outlives_the_settle {

  private static final int K = 4;
  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");
  private static final LedgerPoint BASE = point(100);

  @AfterEach
  void clearTheFlags() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
  }

  /**
   * (−) Mid-adoption: the UTxO has applied block 121, the ledger is at 120, the chain store's tip
   * is 121 (durable 117). The window's anchor is 116; the settle must leave it pinnable.
   */
  @Test
  void aSettleWhileTheChainStoreLeadsByOneKeepsTheAnchor(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.utxoOnly(121);
      n.sink.persistUpTo(121 - K); // the chain store's durable tip

      LedgerPoint anchor = n.resolver.window().get(0);
      assertEquals(point(116), anchor, "fixture: the anchor is the (k+1)-th newest ledger point");
      assertPinnable(n, anchor);
      assertTrue(n.lsm.highestFlushedSlot() > BASE.slot(), "the settle still settled");
    }
  }

  /**
   * (−) Catch-up: the chain store holds blocks far past the sinks, so its durable tip (156) is past
   * the UTxO's tip. Without a floor the settle folds the whole volatile window.
   */
  @Test
  void aSettleWhileTheChainStoreLeadsByManyKeepsTheAnchor(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.utxoOnly(121);
      n.sink.persistUpTo(160 - K);

      assertPinnable(n, n.resolver.window().get(0));
      n.ledgerOnly(121); // the adoption commits; the anchor moves to 117
      assertPinnable(n, n.resolver.window().get(0));
    }
  }

  /** (−) The acquire itself: after such a settle {@code ImmutableTip} acquires at the anchor. */
  @Test
  void immutableTipAcquiresTheAnchorAfterTheSettle(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.utxoOnly(121);
      n.sink.persistUpTo(121 - K);

      PastPointResolver.Result r = n.resolver.acquire(null, true);
      assertEquals(AcquireOutcome.ACQUIRED, r.outcome(), "ImmutableTip after the settle");
      assertEquals(116, r.capture().tip().point().slotNo(), "at the anchor");
      r.capture().release().run();
      assertEquals(0, n.sink.pinCount(), "released");
    }
  }

  /** (+) The shadow is bound too, so it keeps the same floor. */
  @Test
  void theShadowKeepsTheSameFloor(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.utxoOnly(121);
      n.sink.persistUpTo(121 - K);

      assertPinnable(n, n.resolver.window().get(0));
    }
  }

  /** (+) Both off: nothing pins, and the settle folds to the durable tip exactly as on master. */
  @Test
  void withPastPointsOffTheSettleIsMasters(@TempDir Path dir) throws Exception {
    try (Node n = new Node(dir)) {
      n.follow(101, 120);
      n.utxoOnly(121);
      n.sink.persistUpTo(121 - K);
      assertEquals(117, n.lsm.highestFlushedSlot(), "settled to the durable tip");

      n.sink.persistUpTo(160 - K);
      assertEquals(121, n.lsm.highestFlushedSlot(), "settled to the UTxO's tip");
    }
  }

  private static void assertPinnable(Node n, LedgerPoint p) {
    Optional<UtxoPin> pin = n.sink.pin(p);
    assertTrue(
        pin.isPresent(),
        "the UTxO still pins " + p.slot() + " (settled to " + n.lsm.highestFlushedSlot() + ")");
    pin.get().close();
  }

  // ---- fixture: a real MultiForkUtxoSink and ledger tracker, wired by PastPointWiring --------

  private static final class Node implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxoSink sink;
    final LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    final AtomicLong chainTip = new AtomicLong(BASE.slot());
    final PastPointResolver resolver;

    Node(Path dir) throws Exception {
      Path tables = writeTables(dir);
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(
                          txid(0xAA),
                          0,
                          MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET)),
                      new RawUtxoStore.Entry(
                          txid(0xBB),
                          1,
                          MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG2), NET)))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm = new SnapshotUtxoLsm(tables, NET, base, overlay, BASE, K, 1000, dir.resolve("point"));
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      sink = new MultiForkUtxoSink(forks, "main", lsm, BASE, K, 1000, null);
      tracker.ledgerState().seedJournalAnchor(BASE);
      ChainReader reader =
          new ChainReader() {
            @Override
            public Tip tip() {
              long s = chainTip.get();
              return new Tip(new Point(s, hashFor(s)), s);
            }

            @Override
            public Optional<Point> findIntersect(List<Point> points) {
              return Optional.empty();
            }

            @Override
            public Optional<ServedHeader> nextHeader(Point cursor) {
              return Optional.empty();
            }

            @Override
            public Optional<byte[]> block(Point point) {
              return Optional.empty();
            }
          };
      ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
      LocalStateQueryDispatcher queries = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
      // The production wiring: it decides, from the flags, what the sink keeps.
      PastPointWiring.bind(queries, live, reader, tracker, null, sink, null, null, K, null);
      // The same resolution over the same sink, with the chain store's header reads stubbed (the
      // dispatcher's resolver reads them from a ChainDb this fixture does not have).
      resolver =
          new PastPointResolver(
              tracker,
              null,
              p -> sink.pin(p).map(pin -> new PastPointResolver.PinnedUtxo(pin, pin::close)),
              live,
              reader,
              p -> OptionalLong.of(p.slot()),
              p -> Optional.of(Era.CONWAY),
              PastPointResolver.AdoptionOrdering.NONE,
              K,
              () -> true);
    }

    /** Store and adopt blocks {@code from..to}: chain store, UTxO, then ledger. */
    void follow(long from, long to) {
      for (long s = from; s <= to; s++) {
        utxoOnly(s);
        ledgerOnly(s);
      }
    }

    /** The block is stored and the UTxO has applied it; the ledger has not committed it yet. */
    void utxoOnly(long slot) {
      chainTip.set(Math.max(chainTip.get(), slot));
      sink.applyBlock(point(slot), conwayBlock());
    }

    void ledgerOnly(long slot) {
      tracker.applyBlock(point(slot), conwayBlock());
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, hashFor(slot));
  }

  private static byte[] hashFor(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[31] = 0x3F;
    return h;
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  /** The snapshot UTxO-HD {@code tables} map, two entries. */
  private static Path writeTables(Path dir) throws Exception {
    Files.createDirectories(dir);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(memPackTxIn(0xAA, 0)).writeBytes(TAG0);
    w.writeBytes(memPackTxIn(0xBB, 1)).writeBytes(TAG2);
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static byte[] memPackTxIn(int fill, int ix) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    byte[] header =
        new CborWriter()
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
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
