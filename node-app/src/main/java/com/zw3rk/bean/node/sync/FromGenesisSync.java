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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Trustless from-genesis sync over N2N (M8-net, stage 3): intersect at <b>origin</b> on a peer,
 * stream the chain forward, and feed every block through the {@link ChainStore} (validate + chain-
 * link + store) — building the settled chain from the network with no Mithril snapshot.
 *
 * <p>Throughput shape: ChainSync is <b>pipelined</b> — a window of {@code MsgRequestNext} is sent
 * ahead and the headers collected in one round-trip — then the whole window is {@link
 * BlockFetchClient#fetchRange fetched as one range} (one request → the batch). The header→{@link
 * Point} per era comes from {@link EraHeaderPoint#fromNs8Header} (Byron + segwit, verified live).
 * BlockFetch delivers blocks {@code #6.24}-wrapped, so each is unwrapped before the store.
 *
 * <p>Consensus (header) enforcement is layered separately (the staking-ledger long pole); this is
 * the ledger + structural-continuity sync that produces the download and the validated store.
 */
public final class FromGenesisSync {

  private final String host;
  private final int port;
  private final long networkMagic;
  private final long byronSlotsPerEpoch;
  private final ChainStore store;
  private final int window;

  public FromGenesisSync(
      String host,
      int port,
      long networkMagic,
      long byronSlotsPerEpoch,
      ChainStore store,
      int window) {
    this.host = host;
    this.port = port;
    this.networkMagic = networkMagic;
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    this.store = store;
    this.window = window;
  }

  /** What one sync run accomplished. */
  public record Result(long blocksStored, long chainLinkViolations, long witnessViolations) {}

  /**
   * Sync forward from origin until {@code maxBlocks} blocks are stored or the peer's tip is
   * reached. Returns the run summary; the {@link ChainStore}/{@link
   * com.zw3rk.bean.storage.ImmutableDb} hold the validated chain.
   */
  public Result run(long maxBlocks) {
    try (Mux mux = Mux.connectTcp(host, port, 15_000)) {
      HandshakeResult hs =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(hs instanceof HandshakeResult.Accepted)) {
        throw new ProtocolException("handshake refused: " + hs);
      }
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

      if (!(cs.findIntersect(List.of(Point.ORIGIN)) instanceof ChainSyncMessage.IntersectFound)) {
        throw new ProtocolException("peer did not accept the origin intersection");
      }
      cs.requestNext(); // the cursor's RollBackward to origin (consume it)

      long stored = 0;
      while (stored < maxBlocks) {
        int w = (int) Math.min(window, maxBlocks - stored);
        List<Point> points = nextWindow(cs, w);
        if (points.isEmpty()) {
          break; // reached the peer's tip
        }
        // We collected exactly this many consecutive points, so cap the batch at that (the
        // slot-span
        // heuristic under-counts across Byron EBBs, which share a slot with their successor).
        List<byte[]> fetched =
            bf.fetchRange(points.get(0), points.get(points.size() - 1), points.size());
        List<byte[]> bare = new ArrayList<>(fetched.size());
        for (byte[] b : fetched) {
          bare.add(unwrap(b));
        }
        store.applyAndStore(bare);
        stored += bare.size();
      }
      return new Result(
          store.storedBlocks(), store.chainLinkViolations(), store.replay().witnessViolations());
    }
  }

  /**
   * Pipeline {@code w} {@code MsgRequestNext} and collect that many RollForward points. Stops early
   * (returning fewer) at the first non-RollForward reply — the peer's tip (AwaitReply) or a
   * RollBackward — which a from-genesis run only meets once it has caught up.
   */
  private List<Point> nextWindow(ChainSyncClient cs, int w) {
    for (int i = 0; i < w; i++) {
      cs.sendRequestNext();
    }
    List<Point> points = new ArrayList<>(w);
    int outstanding = w;
    for (int i = 0; i < w; i++) {
      ChainSyncMessage m = cs.receiveNext();
      outstanding--;
      if (m instanceof ChainSyncMessage.RollForward rf) {
        EraHeaderPoint p = EraHeaderPoint.fromNs8Header(rf.header(), byronSlotsPerEpoch);
        points.add(new Point(p.slot(), p.headerHash()));
      } else {
        break; // tip/rollback — drain the rest so the channel stays in sync
      }
    }
    for (int i = 0; i < outstanding; i++) {
      cs.receiveNext();
    }
    return points;
  }

  /** BlockFetch delivers blocks as {@code #6.24(bstr .cbor block)}; unwrap to the bare block. */
  static byte[] unwrap(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    return r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : block;
  }
}
