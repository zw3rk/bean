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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbWithoutEbTxs;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * rc-2026w44 N2C CertRB inlining through the node's own wiring: {@link NodeToClientServer} over a
 * real Unix socket, the real {@link ChainDb} + {@link ChainDbChainReader}, and the certified EB
 * from the real {@code eb-txs} {@link EbTxStore} through {@link N2cCertRbClosures} (the
 * announcement from the CertRB's parent header in the ChainDb). It checks every N2C version bean
 * negotiates (upstream installs the inlining server for every version: {@code
 * Ouroboros/Consensus/Network/NodeToClient.hs:143-147, 452-462} at {@code 2416493b}), and that a
 * CertRB whose closure is not held ends the whole connection, not just the mini-protocol.
 */
final class Regression_w44_n2c_certrb_inline_node {

  private static final HexFormat HEX = HexFormat.of();
  private static final int HANDSHAKE = 0;
  private static final int LOCAL_CHAIN_SYNC = 5;
  private static final int LOCAL_STATE_QUERY = 7;
  private static final long MAGIC = 164;
  private static final byte[] EB = filled(32, 0xEB);
  private static final byte[] CERT =
      new CborWriter()
          .writeArrayHeader(2)
          .writeBytes(new byte[] {(byte) 0x80, 0, 0, 0})
          .writeBytes(filled(48, 0xC0))
          .toByteArray();
  private static final byte[] TX0 = HEX.parseHex("84a10000a0f6f5");
  private static final byte[] TX1 = HEX.parseHex("84a10001a0f6f4"); // phase-2 invalid
  private static final long PARENT_SLOT = 100;
  private static final long CERT_SLOT = 110;

  private boolean dijkstraWas;

  @TempDir Path dir;

  @BeforeEach
  void dijkstraOn() {
    dijkstraWas = Era.dijkstraEnabled();
    Era.enableDijkstra(true);
  }

  @AfterEach
  void restore() {
    Era.enableDijkstra(dijkstraWas);
  }

  /** A built block: the bare block, its header, its header hash. */
  private record Built(byte[] block, byte[] header, byte[] hash) {}

  private static Built block(
      long blockNo, long slot, byte[] prev, byte[] announcement, boolean certified, byte[] body) {
    byte[] headerBody =
        BlockForge.headerBodyV2(
            blockNo,
            slot,
            prev,
            filled(32, 0x21),
            filled(32, 0x22),
            new BlockForge.VrfCert(filled(64, 0x23), filled(80, 0x24)),
            body.length,
            Blake2b.hash256(body),
            new OperationalCert(filled(32, 0x25), 0, 0, filled(64, 0x26)),
            12,
            0,
            certified,
            Optional.ofNullable(announcement));
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(filled(448, 0x27))
            .toByteArray();
    byte[] block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(body)
            .toByteArray();
    return new Built(block, header, Blake2b.hash256(header));
  }

  /** origin → parent (announces EB at PARENT_SLOT) → CertRB (certifies it), stored in a ChainDb. */
  private record Chain(ChainDb db, Built parent, Built certRb) {}

  private Chain chain() {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] genesis = new byte[32];
    byte[] announcement =
        new CborWriter().writeArrayHeader(2).writeBytes(EB).writeUInt(1000).toByteArray();
    Built parent = block(0, PARENT_SLOT, genesis, announcement, false, HEX.parseHex("8380f6f6"));
    Built certRb =
        block(1, CERT_SLOT, parent.hash(), null, true, cat(HEX.parseHex("8380"), CERT, hex("f6")));
    db.addBlock(
        new ChainDb.Block(0, PARENT_SLOT, parent.hash(), genesis, ns8(parent), parent.block()));
    db.addBlock(
        new ChainDb.Block(1, CERT_SLOT, certRb.hash(), parent.hash(), ns8(certRb), certRb.block()));
    return new Chain(db, parent, certRb);
  }

  private static byte[] ns8(Built b) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.DIJKSTRA_ERA)
        .writeCborInCbor(b.header())
        .toByteArray();
  }

  /** A client connection that negotiated exactly {@code version}. */
  private record Client(SocketChannel socket, Mux mux) implements AutoCloseable {
    @Override
    public void close() throws Exception {
      mux.close();
      socket.close();
    }
  }

  private static Client connect(Path socket, int version) throws Exception {
    SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
    channel.connect(UnixDomainSocketAddress.of(socket));
    Mux mux =
        new Mux(
            new StreamBearer(Channels.newInputStream(channel), Channels.newOutputStream(channel)));
    mux.start();
    MuxChannel hs = mux.channel(HANDSHAKE);
    hs.send(NodeToClientHandshake.proposeVersions(MAGIC, version, version));
    NodeToClientHandshake.Result result = hs.receive(NodeToClientHandshake::decodeResponse);
    assertTrue(result.accepted(), "version " + version + " accepted");
    assertEquals(version, result.version());
    return new Client(channel, mux);
  }

  /** Intersect at origin, take the rollback, then receive the next {@code n} roll-forwards. */
  private static List<ChainSyncMessage.RollForward> follow(MuxChannel ch, int n) {
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, ch.receive(ChainSync::decode));
    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.RollBackward.class, ch.receive(ChainSync::decode));
    List<ChainSyncMessage.RollForward> got = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      ch.send(ChainSync.requestNext());
      got.add((ChainSyncMessage.RollForward) ch.receive(ChainSync::decode));
    }
    return got;
  }

  private static byte[] wrapped(byte[] block) {
    return new CborWriter().writeCborInCbor(block).toByteArray();
  }

  private Path socketPath() {
    return Path.of("/tmp", "cb-n2c-w44-" + System.nanoTime() + ".sock");
  }

  /** A fold that has finished the whole chain: these blocks are history to it. */
  private static CertRbFoldProgress foldedThrough(Chain chain) {
    CertRbFoldProgress progress = new CertRbFoldProgress();
    progress.folded(new LedgerPoint(CERT_SLOT, chain.certRb().hash()));
    return progress;
  }

  private final N2cCertRbStats stats = new N2cCertRbStats(false);

  private static NodeToClientServer server(
      Path socket, Chain chain, EbTxStore ebTxs, N2cCertRbStats stats) throws Exception {
    return new NodeToClientServer(
        socket,
        MAGIC,
        Mempool.witnessesValid(1 << 20),
        q -> {
          throw new IllegalStateException("no queries");
        },
        new ChainDbChainReader(chain.db()),
        N2cCertRbClosures.of(chain.db(), null, ebTxs, foldedThrough(chain), stats, 5_000),
        stats);
  }

  @Test
  @Timeout(60)
  void everyN2cVersionGetsTheCertRbWithItsEbTransactionsFromTheSidecar() throws Exception {
    Chain chain = chain();
    Path socket = socketPath();
    try (EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs"));
        NodeToClientServer server = server(socket, chain, ebTxs, stats)) {
      ebTxs.put(PARENT_SLOT, EB, List.of(TX0, TX1));
      server.start();
      // 82 08 | 82 header | 83 | 82 TX0 TX1 | cert | f6 (upstream inlineCertifiedEbTxs).
      byte[] expected =
          cat(hex("820882"), chain.certRb().header(), hex("8382"), TX0, TX1, CERT, hex("f6"));
      for (int v = NodeToClientHandshake.MIN_VERSION; v <= NodeToClientHandshake.MAX_VERSION; v++) {
        try (Client client = connect(socket, v)) {
          List<ChainSyncMessage.RollForward> got =
              follow(client.mux().channel(LOCAL_CHAIN_SYNC), 2);
          assertArrayEquals(wrapped(chain.parent().block()), got.get(0).header(), "v" + v);
          assertEquals(
              HEX.formatHex(wrapped(expected)), HEX.formatHex(got.get(1).header()), "v" + v);
        }
      }
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  @Test
  @Timeout(60)
  void aCertRbWhoseClosureIsNotHeldEndsTheWholeConnection() throws Exception {
    Chain chain = chain();
    Path socket = socketPath();
    try (EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs")); // the EB was never stored
        NodeToClientServer server = server(socket, chain, ebTxs, stats)) {
      server.start();
      try (Client client = connect(socket, NodeToClientHandshake.MAX_VERSION)) {
        MuxChannel ch = client.mux().channel(LOCAL_CHAIN_SYNC);
        List<ChainSyncMessage.RollForward> got = follow(ch, 1);
        assertArrayEquals(wrapped(chain.parent().block()), got.get(0).header());
        ch.send(ChainSync.requestNext());
        // The CertRB is not sent as stored: the connection ends, every mini-protocol with it.
        assertThrows(MuxException.class, () -> ch.receive(ChainSync::decode));
        MuxChannel query = client.mux().channel(LOCAL_STATE_QUERY);
        assertFalse(query.isOpen(), "the state-query channel closed with it");
      }
      assertEquals(1, stats.endedCount(CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE));
    } finally {
      Files.deleteIfExists(socket);
    }
  }

  @Test
  void theSourceReadsTheParentsAnnouncementAndTheSidecar() throws Exception {
    Chain chain = chain();
    try (EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs"))) {
      ebTxs.put(PARENT_SLOT, EB, List.of(TX0));
      var source =
          N2cCertRbClosures.of(chain.db(), null, ebTxs, foldedThrough(chain), stats, 5_000);
      var announced = source.announcementOf(chain.parent().hash()).orElseThrow();
      assertEquals(PARENT_SLOT, announced.slot());
      assertArrayEquals(EB, announced.ebHash());
      assertTrue(source.announcementOf(chain.certRb().hash()).isEmpty(), "announces nothing");
      assertTrue(source.announcementOf(filled(32, 1)).isEmpty(), "not stored");
      Point certRb = Point.at(CERT_SLOT, chain.certRb().hash());
      assertArrayEquals(TX0, source.closure(PARENT_SLOT, EB, certRb).orElseThrow().get(0));
      assertTrue(source.closure(PARENT_SLOT + 1, EB, certRb).isEmpty(), "keyed by (slot, EB hash)");
    }
    assertTrue(
        N2cCertRbClosures.of(chain.db(), null, null, new CertRbFoldProgress(), stats)
            .announcementOf(chain.parent().hash())
            .isEmpty(),
        "no eb-txs store: no source");
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s);
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
