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
import com.zw3rk.bean.diagnostics.BlockDiagnostics;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * One-shot probe / live verifier (M8-net): intersect at origin on a live peer, decode each
 * RollForward header to a chain point via {@link EraHeaderPoint#fromNs8Header}, then <b>BlockFetch
 * that exact point</b> — the peer returning the block is definitive proof the point (and so the
 * per-era header hash) is right. Also checks chain-linkage and cross-checks the Byron hash against
 * the full-block {@link BlockDiagnostics#byronBlockHash(byte[])} diagnostic.
 *
 * <pre>
 * gradle :node-ops-tools:genesisSyncProbe -PprobeArgs="&lt;host&gt; &lt;port&gt; &lt;magic&gt; [n]"
 * </pre>
 */
public final class GenesisSyncProbe {

  private static final long BYRON_SLOTS_PER_EPOCH = 21600;

  private GenesisSyncProbe() {}

  public static void main(String[] args) throws Exception {
    run(args, MuxTransport::connect, System.out);
  }

  static void run(String[] args, TransportFactory transportFactory, PrintStream out)
      throws Exception {
    String host = args.length > 0 ? args[0] : "backbone.cardano.iog.io";
    int port = args.length > 1 ? Integer.parseInt(args[1]) : 3001;
    long magic = args.length > 2 ? Long.parseLong(args[2]) : 764824073L; // mainnet
    int n = args.length > 3 ? Integer.parseInt(args[3]) : 6;
    HexFormat hex = HexFormat.of();

    try (ProbeTransport transport = transportFactory.connect(host, port, 15_000)) {
      HandshakeResult hs = transport.negotiate(magic);
      if (!(hs instanceof HandshakeResult.Accepted)) {
        out.println("handshake refused: " + hs);
        return;
      }
      out.println("intersect@origin: " + transport.findOrigin());

      byte[] prevHashSeen = null;
      int verified = 0;
      for (int i = 0; i < n; i++) {
        ChainSyncMessage m = transport.requestNext();
        if (!(m instanceof ChainSyncMessage.RollForward rf)) {
          out.println("update[" + i + "]: " + m);
          continue;
        }
        EraHeaderPoint p = EraHeaderPoint.fromNs8Header(rf.header(), BYRON_SLOTS_PER_EPOCH);
        Point point = new Point(p.slot(), p.headerHash());
        List<byte[]> blocks = transport.fetch(point);
        boolean fetched = !blocks.isEmpty();
        String xcheck = "";
        if (fetched && p.eraArm() == 0) {
          byte[] fullHash = BlockDiagnostics.byronBlockHash(unwrap(blocks.get(0)));
          xcheck =
              " byronFullHash=" + (Arrays.equals(fullHash, p.headerHash()) ? "MATCH" : "MISMATCH");
        }
        boolean linked = prevHashSeen == null || Arrays.equals(p.prevHash(), prevHashSeen);
        out.printf(
            "[%d] era=%d blockNo=%d slot=%d hash=%s fetched=%s(%dB) linked=%s%s%n",
            i,
            p.eraArm(),
            p.blockNo(),
            p.slot(),
            hex.formatHex(p.headerHash()),
            fetched,
            fetched ? blocks.get(0).length : 0,
            linked,
            xcheck);
        if (fetched && linked) {
          verified++;
        }
        prevHashSeen = p.headerHash();
      }
      out.println("verified " + verified + "/" + n + " points (fetched + chain-linked)");
    }
  }

  @FunctionalInterface
  interface TransportFactory {
    ProbeTransport connect(String host, int port, int timeoutMillis) throws Exception;
  }

  interface ProbeTransport extends AutoCloseable {
    HandshakeResult negotiate(long magic) throws Exception;

    ChainSyncMessage findOrigin() throws Exception;

    ChainSyncMessage requestNext() throws Exception;

    List<byte[]> fetch(Point point) throws Exception;

    @Override
    void close() throws Exception;
  }

  private static final class MuxTransport implements ProbeTransport {
    private final Mux mux;
    private ChainSyncClient chainSync;
    private BlockFetchClient blockFetch;

    private MuxTransport(Mux mux) {
      this.mux = mux;
    }

    private static MuxTransport connect(String host, int port, int timeoutMillis) throws Exception {
      return new MuxTransport(Mux.connectTcp(host, port, timeoutMillis));
    }

    @Override
    public HandshakeResult negotiate(long magic) throws Exception {
      return HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
    }

    @Override
    public ChainSyncMessage findOrigin() throws Exception {
      return chainSync().findIntersect(List.of(Point.ORIGIN));
    }

    @Override
    public ChainSyncMessage requestNext() throws Exception {
      return chainSync().requestNext();
    }

    @Override
    public List<byte[]> fetch(Point point) throws Exception {
      return blockFetch().fetchRange(point, point);
    }

    @Override
    public void close() throws Exception {
      mux.close();
    }

    private ChainSyncClient chainSync() {
      if (chainSync == null) {
        chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      }
      return chainSync;
    }

    private BlockFetchClient blockFetch() {
      if (blockFetch == null) {
        blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      }
      return blockFetch;
    }
  }

  /** BlockFetch delivers blocks as {@code #6.24(bstr .cbor block)}; unwrap to the bare block. */
  private static byte[] unwrap(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    return r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : block;
  }
}
