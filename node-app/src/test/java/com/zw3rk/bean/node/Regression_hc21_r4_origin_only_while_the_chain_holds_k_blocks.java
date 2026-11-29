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
 * HC21 review 4, R4-1: the ledger tracker and the UTxO sink fold only Conway-shaped blocks, so on a
 * public network's from-genesis sync Origin stayed the past-point window's anchor through all of
 * Byron–Babbage: {@code VolatileTip} answered Origin instead of the chain's tip, {@code []} kept
 * acquiring, and {@code ImmutableTip} was Origin. Upstream's anchor is Origin only while the chain
 * holds at most k blocks (ouroboros-consensus 0ce94ef21 {@code V2.hs:572-577}, {@code anchorNewest
 * k}). Now: Origin is honoured only then; while the ledger has folded nothing the chain holds, the
 * tip targets take the tip-only path; and a session at Origin is in the era of the chain's first
 * block (Byron on the public networks; {@code Cardano/Node.hs:961-979}), not the node's current
 * era. The reviewer's {@code Hc21R4OriginProbe}: Babbage-arm blocks the ledger and the UTxO skip, k
 * = 4.
 */
final class Regression_hc21_r4_origin_only_while_the_chain_holds_k_blocks {

  private static final int K = 4;
  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] GET_CHAIN_POINT =
      new CborWriter().writeArrayHeader(1).writeUInt(3).toByteArray();

  @AfterEach
  void clearTheFlags() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
  }

  /** (−) 20 pre-Conway blocks: the tip targets name the chain's tip, and Origin is too old. */
  @Test
  void pastTheFirstKChainBlocksOriginIsNoLongerTheAnchor(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.followPreConway(1, 20);

      Acquisition tip = n.queries.acquireSession(null, false);
      assertEquals(AcquireOutcome.ACQUIRED, tip.outcome(), "VolatileTip");
      assertArrayEquals(
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(20)
              .writeBytes(point(20).hash())
              .toByteArray(),
          tip.session().answer(GET_CHAIN_POINT),
          "VolatileTip names the chain's tip, as master and upstream");
      tip.release().run();
      assertEquals(
          AcquireOutcome.POINT_TOO_OLD,
          n.queries.acquireSession(ORIGIN_CBOR, false).outcome(),
          "[]: the chain holds more than k blocks");
      assertEquals(
          AcquireOutcome.POINT_TOO_OLD,
          n.queries.acquireSession(null, true).outcome(),
          "ImmutableTip: upstream's is a block this window does not hold (named divergence)");
      Acquisition atTip = n.queries.acquireSession(pointCbor(point(20)), false);
      assertEquals(AcquireOutcome.ACQUIRED, atTip.outcome(), "SpecificPoint at the chain's tip");
      atTip.release().run();
      assertEquals(0, n.sink.pinCount());
    }
  }

  /**
   * (−) Three pre-Conway blocks (the chain holds at most k): Origin is still the anchor and its
   * session is in the first block's era (Byron here), while VolatileTip is the chain's tip.
   */
  @Test
  void withinTheFirstKChainBlocksOriginIsInTheFirstBlocksEra(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.followPreConway(1, 3);

      PastPointResolver.Result origin = n.resolver.acquire(ORIGIN_CBOR, false);
      assertEquals(AcquireOutcome.ACQUIRED, origin.outcome(), "[]");
      assertEquals(Era.BYRON, origin.capture().era(), "the chain's first era");
      origin.capture().release().run();
      PastPointResolver.Result imm = n.resolver.acquire(null, true);
      assertTrue(imm.capture().tip().point().isOrigin(), "ImmutableTip is Origin");
      imm.capture().release().run();

      Acquisition tip = n.queries.acquireSession(null, false);
      assertArrayEquals(
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(3)
              .writeBytes(point(3).hash())
              .toByteArray(),
          tip.session().answer(GET_CHAIN_POINT),
          "VolatileTip names the chain's tip");
      tip.release().run();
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
              return new Tip(new Point(p.slot(), p.hash()), chain.size() - 1L); // from 0
            }

            @Override
            public Optional<Point> findIntersect(List<Point> points) {
              return Optional.empty();
            }

            @Override
            public Optional<ServedHeader> nextHeader(Point cursor) {
              // The chain's first block is a Byron one ([0, #6.24(...)], ns8 era index 0).
              if (!cursor.isOrigin() || chain.isEmpty()) {
                return Optional.empty();
              }
              LedgerPoint first = chain.get(0);
              byte[] ns8 =
                  new CborWriter()
                      .writeArrayHeader(2)
                      .writeUInt(0)
                      .writeTag(24)
                      .writeBytes(new byte[] {(byte) 0x80})
                      .toByteArray();
              return Optional.of(new ServedHeader(new Point(first.slot(), first.hash()), ns8));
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

    /** Pre-Conway (Babbage-arm) blocks, which the ledger, the UTxO and governance skip. */
    void followPreConway(long from, long to) {
      for (long s = from; s <= to; s++) {
        LedgerPoint p = point(s);
        byte[] b = conwayBlock().clone();
        b[1] = (byte) Era.BABBAGE.blockArm(); // [2-array, small uint arm, ...]
        sink.applyBlock(p, b);
        tracker.applyBlock(p, b);
        governance.applyBlock(p, b);
        chain.add(p);
      }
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

  private static byte[] pointCbor(LedgerPoint p) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(p.slot())
        .writeBytes(p.hash())
        .toByteArray();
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
