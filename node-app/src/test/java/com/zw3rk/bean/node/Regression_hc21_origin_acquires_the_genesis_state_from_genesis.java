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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.Acquisition;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.PastPointResolver;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21, owner decision 2026-11-22: Origin acquisition. Upstream's LedgerDB on a from-genesis start
 * is an empty sequence anchored at the genesis state, whose tip is Origin (ouroboros-consensus
 * 0ce94ef21 {@code Storage/LedgerDB/V2.hs:86-89}, {@code initFromGenesis}). So while the immutable
 * tip is still Origin (the first k blocks), {@code ImmutableTip} acquires the genesis state ({@code
 * V2.hs:626-633}: {@code anchorHandle}) and {@code SpecificPoint []} acquires it too ({@code
 * V2/LedgerSeq.hs:508-512}: {@code rollback} to the anchor's own tip). After k blocks the anchor is
 * a block and {@code []} is {@code PointTooOld}. Bean answered {@code ImmutableTip} with the oldest
 * retained block and refused {@code []}.
 *
 * <p>Fixture: a from-genesis boot (the UTxO is the genesis UTxO at {@code
 * FullNodeMain.GENESIS_POINT}, the ledger and governance trackers have folded nothing and name no
 * anchor), wired by {@link PastPointWiring}, k = 4. Block 1 spends the genesis output, so the
 * genesis state is visible.
 */
final class Regression_hc21_origin_acquires_the_genesis_state_from_genesis {

  private static final int K = 4;
  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] EMPTY_UTXO = new CborWriter().writeMapHeader(0).toByteArray();
  private static final byte[] GENESIS_KEY =
      new CborWriter()
          .writeTag(258)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(txid(0xAA))
          .writeUInt(0)
          .toByteArray();

  @AfterEach
  void clearTheFlags() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
  }

  /**
   * (−) Three blocks after genesis (fewer than k): ImmutableTip and {@code []} acquire the genesis
   * state, in which the genesis output block 1 spent is still unspent.
   */
  @Test
  void inTheFirstKBlocksImmutableTipAndOriginAcquireTheGenesisState(@TempDir Path dir)
      throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(1, 3);
      assertArrayEquals(EMPTY_UTXO, n.lsm.byTxIn(GENESIS_KEY), "fixture: block 1 spent it");

      PastPointResolver.Result imm = n.resolver.acquire(null, true);
      assertEquals(AcquireOutcome.ACQUIRED, imm.outcome(), "ImmutableTip");
      assertTrue(imm.capture().tip().point().isOrigin(), "ImmutableTip is Origin, the anchor");
      assertFalse(
          Arrays.equals(EMPTY_UTXO, imm.capture().state().utxoByTxInCbor(GENESIS_KEY)),
          "the genesis output is unspent at Origin");
      imm.capture().release().run();

      PastPointResolver.Result origin = n.resolver.acquire(ORIGIN_CBOR, false);
      assertEquals(AcquireOutcome.ACQUIRED, origin.outcome(), "SpecificPoint []");
      assertTrue(origin.capture().tip().point().isOrigin());
      origin.capture().release().run();
      assertEquals(0, n.sink.pinCount(), "released");
    }
  }

  /** (+) Before any block, through the dispatcher: Origin acquires and answers as genesis. */
  @Test
  void beforeTheFirstBlockOriginAcquiresAndAnswersAsGenesis(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      for (boolean immutable : new boolean[] {true, false}) {
        Acquisition a = n.queries.acquireSession(immutable ? null : ORIGIN_CBOR, immutable);
        assertEquals(AcquireOutcome.ACQUIRED, a.outcome(), immutable ? "ImmutableTip" : "[]");
        assertArrayEquals(
            new CborWriter().writeArrayHeader(0).toByteArray(),
            a.session().answer(new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray()),
            "GetChainPoint: []");
        assertArrayEquals(
            new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray(),
            a.session().answer(new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray()),
            "GetChainBlockNo: Origin");
        a.release().run();
      }
    }
  }

  /** (+) After k+1 blocks the anchor is block 1: {@code []} is PointTooOld again. */
  @Test
  void afterKBlocksOriginIsTooOld(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.follow(1, K + 1);
      assertEquals(
          AcquireOutcome.POINT_TOO_OLD, n.resolver.acquire(ORIGIN_CBOR, false).outcome(), "[]");
      PastPointResolver.Result imm = n.resolver.acquire(null, true);
      assertEquals(1, imm.capture().tip().point().slotNo(), "ImmutableTip: block 1");
      imm.capture().release().run();
    }
  }

  /** (+) Flags off: nothing is seeded or pinned; the default acquire is master's. */
  @Test
  void withPastPointsOffNothingIsSeeded(@TempDir Path dir) throws Exception {
    try (Node n = new Node(dir)) {
      assertEquals(List.of(), n.tracker.retainedPoints(), "no anchor, no typed priors");
      assertFalse(n.tracker.recordsTypedPriors());
      n.follow(1, 3);
      assertEquals(0, n.sink.pinCount());
    }
  }

  private static final byte[] ORIGIN_CBOR = new CborWriter().writeArrayHeader(0).toByteArray();

  // ---- fixture: a from-genesis boot ------------------------------------------------------------

  private static final class Node implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxoSink sink;
    final LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    final GovernanceTracker governance =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY);
    final List<LedgerPoint> chain = new ArrayList<>();
    final LocalStateQueryDispatcher queries;
    final PastPointResolver resolver;

    Node(Path dir) throws Exception {
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(
                          txid(0xAA),
                          0,
                          MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), NET)))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm =
          new SnapshotUtxoLsm(null, NET, base, overlay, FullNodeMain.GENESIS_POINT, K, 1000, null);
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      sink = new MultiForkUtxoSink(forks, "main", lsm, FullNodeMain.GENESIS_POINT, K, 1000, null);
      ChainReader reader =
          new ChainReader() {
            @Override
            public Tip tip() {
              if (chain.isEmpty()) {
                return new Tip(Point.ORIGIN, 0);
              }
              LedgerPoint p = chain.get(chain.size() - 1);
              return new Tip(new Point(p.slot(), p.hash()), chain.size());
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
      ChainNodeQueryState live = new ChainNodeQueryState(reader, lsm);
      queries = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
      PastPointWiring.bind(queries, live, reader, tracker, governance, sink, null, null, K);
      resolver =
          new PastPointResolver(
              tracker,
              governance,
              p -> sink.pin(p).map(pin -> new PastPointResolver.PinnedUtxo(pin, pin::close)),
              live,
              reader,
              p -> OptionalLong.of(chain.indexOf(p) + 1L),
              p -> Optional.of(Era.CONWAY),
              PastPointResolver.AdoptionOrdering.NONE,
              K,
              () -> true);
    }

    /** Blocks at slots {@code from..to}; block 1 spends the genesis output. */
    void follow(long from, long to) {
      for (long s = from; s <= to; s++) {
        LedgerPoint p = point(s);
        sink.applyBlock(p, s == 1 ? spendGenesisBlock() : conwayBlock());
        tracker.applyBlock(p, conwayBlock());
        governance.applyBlock(p, conwayBlock());
        chain.add(p);
      }
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    h[31] = 0x6E;
    return new LedgerPoint(slot, h);
  }

  /** A block whose one transaction spends the genesis output and creates one. */
  private static byte[] spendGenesisBlock() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    Arrays.fill(addr, 1, 29, (byte) 0x31);
    byte[] out =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(1_000_000L)
            .toByteArray();
    CborWriter b = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(1);
    b.writeArrayHeader(2).writeBytes(txid(0xAA)).writeUInt(0);
    b.writeUInt(1).writeArrayHeader(1).writeEncoded(out);
    b.writeUInt(2).writeUInt(0);
    return block(b.toByteArray());
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    return block(null);
  }

  /** A Conway block with no transaction, or with {@code txBody} and an empty witness set. */
  private static byte[] block(byte[] txBody) {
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
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header);
    if (txBody == null) {
      w.writeArrayHeader(0).writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeEncoded(txBody).writeArrayHeader(1).writeMapHeader(0);
    }
    return w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }
}
