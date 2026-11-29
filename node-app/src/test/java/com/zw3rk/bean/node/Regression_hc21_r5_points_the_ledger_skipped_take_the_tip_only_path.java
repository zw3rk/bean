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
 * HC21 review 5, R5-1: during a public network's from-genesis sync, while the ledger has folded
 * none of the chain store's blocks (they are pre-Conway), a {@code SpecificPoint} at an on-chain
 * block that is not the tip was {@code PointNotOnChain}: the window holds no block point and the
 * point's slot is above Origin. Master answered it on the tip-only path ({@code PointTooOld} for an
 * older slot), and upstream refuses everything older than its anchor {@code PointTooOld}. Every
 * block point now takes the tip-only path while the ledger has skipped the chain. The reviewer's
 * {@code Hc21R5OriginProbe}: 20 Babbage-arm blocks, k = 4.
 */
final class Regression_hc21_r5_points_the_ledger_skipped_take_the_tip_only_path {

  private static final int K = 4;
  private static final HexFormat HEX = HexFormat.of();
  private static final int NET = 0;
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  @AfterEach
  void clearTheFlags() {
    System.clearProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY);
    System.clearProperty(LocalStateQueryDispatcher.SHADOW_PROPERTY);
  }

  /** (−) On-chain blocks below the tip are PointTooOld, as master; the tip acquires. */
  @Test
  void onChainPointsBelowTheTipArePointTooOld(@TempDir Path dir) throws Exception {
    System.setProperty(LocalStateQueryDispatcher.PAST_POINTS_PROPERTY, "true");
    try (Node n = new Node(dir)) {
      n.followPreConway(1, 20);
      for (long s : new long[] {19, 16, 2}) {
        assertEquals(
            AcquireOutcome.POINT_TOO_OLD,
            n.queries.acquireSession(pointCbor(point(s)), false).outcome(),
            "on-chain block at slot " + s);
      }
      Acquisition tip = n.queries.acquireSession(pointCbor(point(20)), false);
      assertEquals(AcquireOutcome.ACQUIRED, tip.outcome(), "the chain's tip");
      tip.release().run();
      assertEquals(
          AcquireOutcome.POINT_NOT_ON_CHAIN,
          n.queries.acquireSession(pointCbor(point(21)), false).outcome(),
          "a point past the tip");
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
