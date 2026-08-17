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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression #199 (serve-fidelity, task #25) — the N2C {@code LocalChainSync} serve ({@link
 * LocalChainSyncServer}) must route the whole block it streams to a local client (cardano-cli /
 * cardano-db-sync, a wallet backend) through the same accept-either body-hash healer ({@link
 * BlockView#canonicalBareBlock}) that {@code BlockFetchServer#serveRange} already applies. Before
 * this fix, {@link LocalChainSyncServer}'s {@code wrappedBlock} CBOR-in-CBOR wrapped {@link
 * ChainReader#block} verbatim, so a corrupted (definite-committed but wire-reframed-indefinite,
 * block-67555's class) non-segregated Dijkstra body would be re-emitted to an N2C client one byte
 * short of its header's committed hash even though BlockFetch-serve already heals it.
 *
 * <p>Drives the real {@link LocalChainSyncServer} over a loopback socket pair (mirrors {@code
 * LocalChainSyncLoopbackTest}'s harness) with a {@link ChainReader} stub serving a fixture block,
 * and asserts the {@code RollForward} payload the client receives carries the header-consistent
 * (healed) body — the same shape as {@code Regression_dijkstra_nonseg_bodyhash_definite_txarray}'s
 * serve-egress assertions, transplanted onto the N2C LocalChainSync serve path.
 *
 * <p>The corrupted-body case is a small SYNTHETIC block (a handful of fake transactions), not the
 * real 67555 fixture ({@code rb-67555-dijkstra-nonseg-330tx.cbor}, ~66&nbsp;KB): {@link
 * ChainSync#decode} enforces a 16&nbsp;KB {@code MAX_HEADER_BYTES} cap on the N2C RollForward
 * payload (a pre-existing, unrelated client-side guard — see {@code ChainSync.java}), which the
 * real fixture's whole-block RollForward exceeds. &gt;23 fake txs is enough to make {@link
 * DijkstraNonSegregatedBody.Framing#ENCODE_SEQ}'s definite/indefinite framings diverge (the same
 * split the real fixture exhibits) while staying well under the cap. The no-op guards below still
 * use the real (small) Conway/segregated fixtures.
 */
final class Regression_199_n2c_localchainsync_bodyhash_healing {

  private static final int LOCAL_CHAIN_SYNC = 5; // N2C mini-protocol id
  private static final Point P0 = Point.at(1657673, new byte[] {1});
  private static final int DIJKSTRA_BLOCK_ARM = Era.DIJKSTRA.blockArm();

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_199_n2c_localchainsync_bodyhash_healing.class.getResourceAsStream(
            "/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  // ---- a small synthetic Dijkstra non-segregated block (avoids the 16 KB N2C RollForward cap) ---

  private static byte[] fakeTx(int i) {
    return new CborWriter().writeArrayHeader(1).writeUInt(i).toByteArray();
  }

  private static List<byte[]> fakeTxs(int n) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(fakeTx(i));
    }
    return txs;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Dijkstra {@code [header_body(10 fields), body_signature]} committing (bodyHash, bodySize).
   */
  private static byte[] dijkstraHeader(byte[] bodyHash, long bodySize) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(P0.slotNo()) // 1 slot
        .writeNull() // 2 prev_hash (genesis successor)
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert = [output, proof]
        .writeUInt(bodySize) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(12)
        .writeUInt(0) // 9 protocol_version = [major=12 (Dijkstra), minor=0]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  /** A bare non-segregated Dijkstra block: {@code [DIJKSTRA_BLOCK_ARM, [header, block_body]]}. */
  private static byte[] dijkstraBareBlock(byte[] header, byte[] body) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(DIJKSTRA_BLOCK_ARM)
        .writeArrayHeader(2)
        .writeEncoded(header)
        .writeEncoded(body)
        .toByteArray();
  }

  /**
   * A synthetic block whose header commits the DEFINITE-framed body hash/size, but whose wire body
   * is reframed INDEFINITE (block 67555's corruption class) — &gt;23 txs so {@link
   * DijkstraNonSegregatedBody.Framing#ENCODE_SEQ} actually goes indefinite.
   */
  private static byte[] corruptedNonSegBlock() {
    List<byte[]> txs = fakeTxs(30);
    byte[] definiteBody =
        DijkstraNonSegregatedBody.serialize(
            Optional.empty(), txs, Optional.empty(), Optional.empty());
    byte[] wireBody =
        DijkstraNonSegregatedBody.serialize(
            DijkstraNonSegregatedBody.Framing.ENCODE_SEQ,
            Optional.empty(),
            txs,
            Optional.empty(),
            Optional.empty());
    byte[] header = dijkstraHeader(Blake2b.hash256(definiteBody), definiteBody.length);
    return dijkstraBareBlock(header, wireBody);
  }

  /** A one-block chain (origin → p0, the tip) serving {@code bareBlock} at p0. */
  private static ChainReader singleBlockReader(byte[] bareBlock) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(P0, 1);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        if (cursor.equals(Point.ORIGIN)) {
          return Optional.of(new ServedHeader(P0, new byte[0]));
        }
        return Optional.empty(); // at the tip
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return point.equals(P0) ? Optional.of(bareBlock) : Optional.empty();
      }
    };
  }

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @AfterEach
  void tearDown() throws IOException {
    for (AutoCloseable c :
        new AutoCloseable[] {clientMux, serverMux, clientChannel, serverChannel}) {
      if (c != null) {
        try {
          c.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
    }
  }

  private void connect() throws IOException {
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
  }

  /**
   * Drive intersect + one RollForward, returning the (unwrapped) block bytes the client received.
   */
  private byte[] streamOneBlock(byte[] bareBlock) throws IOException {
    connect();
    Thread.ofVirtual()
        .start(
            new LocalChainSyncServer(
                    serverMux.responderChannel(LOCAL_CHAIN_SYNC), singleBlockReader(bareBlock))
                ::run);
    MuxChannel ch = clientMux.channel(LOCAL_CHAIN_SYNC);

    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, ch.receive(ChainSync::decode));

    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.RollBackward.class, ch.receive(ChainSync::decode));

    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward forward =
        (ChainSyncMessage.RollForward) ch.receive(ChainSync::decode);
    // RollForward carries the whole block CBOR-in-CBOR (tag 24) wrapped; strip it to compare the
    // served block bytes directly against BlockView.canonicalBareBlock's (bare) output.
    return BlockView.unwrapFetchedBlock(forward.header());
  }

  // ---- red→green: the definite-committed, wire-reframed-indefinite class (block 67555) ----------

  /**
   * THE FIX: a definite-committed non-segregated Dijkstra body whose wire tx-array was corrupted to
   * indefinite (block 67555's class) is healed to the header-committed (definite) framing before
   * LocalChainSync streams it to an N2C client — identical to what {@code
   * BlockFetchServer#serveRange} already does. Pre-fix, {@code wrappedBlock} forwarded the
   * corrupted bytes verbatim.
   */
  @Test
  @Timeout(30)
  void localChainSyncHealsCorruptedNonSegDijkstraBody() throws IOException {
    byte[] bare = corruptedNonSegBlock();
    byte[] served = streamOneBlock(bare);

    byte[] expected = BlockView.canonicalBareBlock(bare);
    assertArrayEquals(
        expected, served, "the served block's body is healed to the header-committed framing");
    assertFalse(
        Arrays.equals(bare, served),
        "sanity: the raw wire block really was corrupted (reframed indefinite) — the fix changed"
            + " something");
    BlockView servedView = BlockView.decode(served);
    assertArrayEquals(
        servedView.header().bodyHash(),
        servedView.computedBodyHash(),
        "the served block's body now hashes to its own header");
    assertArrayEquals(
        BlockView.decode(bare).header().headerHash(),
        servedView.header().headerHash(),
        "healing must not change the block's identity");
  }

  // ---- no-op guards: Conway / segregated blocks are byte-identical
  // --------------------------------

  /** Guard: a Conway block is untouched by the LocalChainSync serve (byte-identical). */
  @Test
  @Timeout(30)
  void localChainSyncLeavesConwayBlockByteIdentical() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    byte[] served = streamOneBlock(bare);
    assertArrayEquals(bare, served, "a Conway block must be served unchanged");
  }

  /** Guard: a segregated (6-segment) Dijkstra ranking block is untouched. */
  @Test
  @Timeout(30)
  void localChainSyncLeavesSegregatedDijkstraBlockByteIdentical() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("rb-81117-dijkstra.cbor"));
    byte[] served = streamOneBlock(bare);
    assertArrayEquals(bare, served, "a segregated Dijkstra ranking block must be served unchanged");
  }
}
