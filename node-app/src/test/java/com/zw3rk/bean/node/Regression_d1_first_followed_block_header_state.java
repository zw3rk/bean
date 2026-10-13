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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * D1: on the single-peer ({@code --target}) follow the header state (the Praos nonces and the
 * operational-certificate counters, which the producer forges with) keeps a header only when the
 * chain store took its block.
 *
 * <p><b>The rule.</b> The Haskell chain rule checks the block sequence before the protocol
 * transition that evolves the nonces, and a block that fails changes no state. At the pin
 * (cardano-ledger a8202cd7f3): {@code prtlSeqChecks} at {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-238}, the previous
 * hash comparison at {@code :233}; it runs first in the chain rule, {@code
 * eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Chain.hs:324-326}, and {@code
 * PRTCL} follows at {@code :362-368}; the nonce fold is {@code UPDN} ({@code Rules/Updn.hs:60-75}),
 * reached only from {@code PRTCL} ({@code Rules/Prtcl.hs:165-171}). {@code lastAppliedHash} is
 * {@code GenesisHash} only at the origin ({@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:459-461}) and CBOR null decodes
 * to {@code GenesisHash} ({@code :132-138}). The relays' revision (cardano-ledger-conway-1.22.1.0)
 * has the same rule: {@code Rules/Prtcl.hs:232-243} (comparison at {@code :238}, {@code UPDN} at
 * {@code :168-174}), {@code Rules/Chain.hs:323-325} then {@code :362-368}, {@code
 * Rules/Updn.hs:60-75}, {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/
 * BHeader.hs:454-456} and {@code :127-133}. The running node applies it in ouroboros-consensus,
 * which is in neither tree: {@code validateHeader} runs {@code validateEnvelope} (with {@code
 * checkPrevHash'}) before {@code updateChainDepState} ({@code HeaderValidation.hs}).
 *
 * <p><b>The defect.</b> With an empty chain store the follower has no tip to route a block by, so
 * every block reached the header check. The check folded the header into the live {@link
 * HeaderMonitor}; the chain store then refused the block because it does not extend the snapshot
 * point, and nothing put the header state back. The nonces then described a chain the node does not
 * hold.
 *
 * <p>These tests drive {@link NodeFollower#follow} against an upstream that serves a real chain
 * over ChainSync and BlockFetch. The posture is the default one: the monitor enforces, the exact
 * chain-extension gate is off. The header check itself is stood in by one that accepts, so the fold
 * is what the tests observe.
 */
final class Regression_d1_first_followed_block_header_state {

  private static final long MAGIC = 2L; // Preview
  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final byte[] GENESIS_MARKER = new byte[0]; // prev_hash encoded as CBOR null

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;

  @BeforeEach
  void armRecordingHalter() {
    previousHalter = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restoreHalter() {
    NodeFatal.arm(previousHalter);
  }

  /**
   * (−) The peer does not hold the snapshot point, so the follow resyncs from the origin and the
   * peer serves its chain from the genesis. Its first block has a null prev_hash; no block of it
   * extends the snapshot point, and the chain store takes none. The nonces must still be those of
   * the snapshot point.
   */
  @Test
  @Timeout(90)
  void aPeerChainFromTheGenesisIsNotFoldedOverASnapshotPointItDoesNotExtend(@TempDir Path dir)
      throws Exception {
    List<ChainDb.Block> peer = peerChain();
    byte[] snapshotHash = filled(32, 0xB0); // a block the peer does not hold
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb serverChain = serverChain(dir, peer);
        ChainDb clientChain =
            snapshotBootChain(dir, new ChainExtension.Parent(7, 5, snapshotHash))) {
      follow(
          dir,
          serverChain,
          clientChain,
          Point.at(5, snapshotHash),
          live,
          () -> verified.get() >= peer.size());

      assertTrue(
          verified.get() >= peer.size(),
          "precondition: each header of the peer's chain reached the header check: "
              + verified.get());
      assertTrue(
          clientChain.tip().isEmpty(),
          "precondition: the chain store took no block, none extends the snapshot point");
      assertEquals(
          seed(),
          live.nonces(),
          "no block was stored, so the nonces are still those of the snapshot point");
      assertArrayEquals(
          monitor(new AtomicInteger()).nextEpochNonce(),
          live.nextEpochNonce(),
          "the next epoch's nonce carries no header of a chain the node does not hold");
    }
  }

  /**
   * (−) The follow starts at the origin over a store that boots at the peer's block 1. The peer's
   * block 0 (null prev_hash) and block 1 do not extend the snapshot point and are not stored;
   * blocks 2 and 3 are. The nonces must be the fold of blocks 2 and 3 alone.
   */
  @Test
  @Timeout(90)
  void onlyTheBlocksTheStoreTookAreFoldedIntoTheNonces(@TempDir Path dir) throws Exception {
    List<ChainDb.Block> peer = peerChain();
    ChainDb.Block snapshotBlock = peer.get(1);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb serverChain = serverChain(dir, peer);
        ChainDb clientChain = snapshotBootChain(dir, parentAt(snapshotBlock))) {
      follow(dir, serverChain, clientChain, Point.ORIGIN, live, () -> tipNo(clientChain) == 3);

      assertEquals(3, tipNo(clientChain), "precondition: the blocks that link were stored");
      assertEquals(
          4, verified.get(), "precondition: all four headers reached the header check once");
      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(headerOf(peer.get(2)));
      reference.check(headerOf(peer.get(3)));
      assertEquals(
          reference.nonces(),
          live.nonces(),
          "the nonces are the fold of the stored chain: blocks 0 and 1 were refused by the store");
      assertArrayEquals(
          reference.nextEpochNonce(),
          live.nextEpochNonce(),
          "the next epoch's nonce is that of the stored chain");
    }
  }

  /**
   * (+) The valid neighbour: the peer holds the snapshot point, and the first block it serves
   * extends it. Every block is stored and every header is folded once.
   */
  @Test
  @Timeout(90)
  void aFirstBlockThatExtendsTheSnapshotPointIsStoredAndFolded(@TempDir Path dir) throws Exception {
    List<ChainDb.Block> peer = peerChain();
    ChainDb.Block snapshotBlock = peer.get(1);
    AtomicInteger verified = new AtomicInteger();
    HeaderMonitor live = monitor(verified);
    try (ChainDb serverChain = serverChain(dir, peer);
        ChainDb clientChain = snapshotBootChain(dir, parentAt(snapshotBlock))) {
      follow(
          dir,
          serverChain,
          clientChain,
          Point.at(snapshotBlock.slotNo(), snapshotBlock.hash()),
          live,
          () -> tipNo(clientChain) == 3);

      assertEquals(3, tipNo(clientChain), "the blocks after the snapshot point are stored");
      assertEquals(2, verified.get(), "each stored block's header was checked once");
      HeaderMonitor reference = monitor(new AtomicInteger());
      reference.check(headerOf(peer.get(2)));
      reference.check(headerOf(peer.get(3)));
      assertEquals(reference.nonces(), live.nonces(), "each stored block is folded once");
    }
  }

  // ---- the follow ------------------------------------------------------------------------------

  /**
   * Follow {@code serverChain} into {@code clientChain} from {@code start} until {@code reached},
   * then stop the follow and wait for it, so the monitor's state is final when this returns.
   */
  private void follow(
      Path dir,
      ChainDb serverChain,
      ChainDb clientChain,
      Point start,
      HeaderMonitor monitor,
      BooleanSupplier reached)
      throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    Upstream upstream = new Upstream(serverChain);
    Thread follower = null;
    try {
      FollowParams params =
          FollowParams.builder(
                  NodeAppLoopbackBind.host(),
                  upstream.port(),
                  MAGIC,
                  clientChain,
                  running::get,
                  200)
              .withFallbackStart(start)
              .withHeaderMonitor(monitor)
              .withDumpDir(dir.resolve("dump"))
              .build();
      follower =
          Thread.ofVirtual()
              .name("test-d1-single-peer")
              .start(
                  () -> {
                    try {
                      NodeFollower.follow(params);
                    } catch (Throwable t) {
                      escaped.set(t);
                    }
                  });
      await(() -> reached.getAsBoolean() || escaped.get() != null, 30_000);
    } finally {
      // The follow blocks in its ChainSync read at the peer's tip. It leaves only when the
      // connection ends, and then does not reconnect because it is no longer running.
      running.set(false);
      upstream.close();
      if (follower != null) {
        follower.interrupt();
        follower.join(20_000);
      }
    }
    assertFalse(follower.isAlive(), "the follow has stopped, so the header state is final");
    assertNull(escaped.get(), "the follow did not fail");
    assertEquals(List.of(), halts, "nothing halted the node");
  }

  private static long tipNo(ChainDb chain) {
    return chain.tip().map(b -> b.blockNo()).orElse(-1L);
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  // ---- stores and header state -----------------------------------------------------------------

  /** The peer's store: its whole chain from the genesis. */
  private static ChainDb serverChain(Path dir, List<ChainDb.Block> chain) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("server")), 2160);
    for (ChainDb.Block block : chain) {
      assertTrue(db.addBlock(block), "fixture: the peer's chain links");
    }
    return db;
  }

  /**
   * The follower's store as a snapshot boot opens it ({@code FullNodeMain.openChainDb}): empty,
   * with the snapshot's chain tip as the parent of its first block, exact chain-extension
   * enforcement off (the default).
   */
  private static ChainDb snapshotBootChain(Path dir, ChainExtension.Parent snapshotTip) {
    return new ChainDb(new ImmutableDb(dir.resolve("client")), 2160, snapshotTip, false);
  }

  private static ChainExtension.Parent parentAt(ChainDb.Block block) {
    return new ChainExtension.Parent(block.blockNo(), block.slotNo(), block.hash());
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /**
   * An enforcing monitor at the snapshot point, over the Preview schedule. Its header check accepts
   * every header and counts it in {@code verified}.
   */
  private static HeaderMonitor monitor(AtomicInteger verified) {
    HeaderMonitor monitor =
        new HeaderMonitor(
            seed(),
            0L,
            EpochSchedule.forNetwork("preview"),
            new PoolDistribution(List.of(), 0L),
            Map.of(),
            Ratio.of(1, 20),
            HeaderMonitor.randomnessStabilisationWindow(432),
            129_600,
            62,
            (raw, nonce, sigma, f, kesPeriod, kesEvolutions, leadership, vrfHash) -> {
              verified.incrementAndGet();
              return true;
            });
    monitor.setEnforce(true);
    return monitor;
  }

  // ---- the peer --------------------------------------------------------------------------------

  /** A ServerSocket upstream serving {@code chain} over ChainSync and BlockFetch. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final ChainDbChainReader reader;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Upstream(ChainDb chain) throws Exception {
      this.serverSocket = NodeAppLoopbackBind.serverSocket();
      this.reader = new ChainDbChainReader(chain);
      Thread.ofVirtual().name("d1-upstream-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("d1-upstream-serve").start(() -> serve(socket));
        } catch (Exception closed) {
          return;
        }
      }
    }

    private void serve(Socket socket) {
      try {
        socket.setTcpNoDelay(true);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          return;
        }
        Thread.ofVirtual()
            .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)::run);
        Thread.ofVirtual()
            .start(
                new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                    ::run);
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // the follow dropped us / we were closed
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best effort
        }
      }
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best effort
      }
    }
  }

  // ---- blocks (as Regression_ws81_single_peer_body_check_is_per_connection) --------------------

  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * The peer's chain from the genesis: blocks 0 to 3 at slots 10 to 40. Block 0 has a null
   * prev_hash; each block has its own VRF output, so each fold is distinct.
   */
  private static List<ChainDb.Block> peerChain() {
    List<ChainDb.Block> chain = new ArrayList<>();
    byte[] prev = GENESIS_MARKER;
    for (int n = 0; n <= 3; n++) {
      ChainDb.Block block = block(bare(n, 10L * (n + 1), prev, 0x40 + n));
      chain.add(block);
      prev = block.hash();
    }
    return chain;
  }

  /** The header of a stored block, decoded as the follow decodes it. */
  private static BlockHeader headerOf(ChainDb.Block block) {
    return BlockHeader.decode(block.header());
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A bare Conway header {@code [header_body(10), kes_signature]}. */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(
            prevHash.length == 0
                ? new byte[] {(byte) 0xf6}
                : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** The stored block: the ns8 ChainSync header and the Conway block BlockFetch serves. */
  private static ChainDb.Block block(byte[] bare) {
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeEncoded(bare)
            .toByteArray();
    BlockHeader h = BlockHeader.decode(ns8);
    byte[] body =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bare)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, body);
  }
}
