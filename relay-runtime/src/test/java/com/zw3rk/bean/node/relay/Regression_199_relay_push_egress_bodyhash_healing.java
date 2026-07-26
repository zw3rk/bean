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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression #199 (serve-fidelity, task #25) — the trusted producer&rarr;relay block PUSH egress
 * ({@link RelayBlockPushClient}) must route a pushed block's body through the same accept-either
 * body-hash healer ({@link BlockView#canonicalBareBlock}) that BlockFetch-serve ({@code
 * BlockFetchServer#serveRange}) already applies. Before this fix, {@link
 * RelayBlockPushClient#run()} forwarded {@code n.block()} verbatim, so a corrupted (definite-
 * committed but wire-reframed-indefinite, block-67555's class) non-segregated Dijkstra body would
 * be pushed to the fly relay one byte short of its header's committed hash — re-emitting the
 * corruption on the fast push path even though the pull/BlockFetch path already heals it.
 *
 * <p>Drives the real {@link RelayBlockPushClient} over an in-process loopback mux (mirrors
 * Regression_172's harness) with a single-shot fake {@link RelayBlockPushClient.BlockSource}, and
 * inspects the raw wire bytes the relay-side responder decodes — the same shape as {@code
 * DijkstraNonSegregatedBodyTest} / {@code Regression_dijkstra_nonseg_bodyhash_definite_txarray}'s
 * serve-egress assertions, transplanted onto the push egress.
 */
final class Regression_199_relay_push_egress_bodyhash_healing {

  /** Both ends must admit the bean-custom push id (0x5250) — outside the default ≤10 mux range. */
  private static final Set<Integer> PUSH_PROTOCOLS =
      Set.of(MiniProtocolId.RELAY_BLOCK_PUSH.number());

  private Mux producerMux; // the producer (initiator) side of the authenticated duplex
  private Mux relayMux; // the relay (responder) side
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() {
    running.set(false);
    if (producerMux != null) {
      producerMux.close();
    }
    if (relayMux != null) {
      relayMux.close();
    }
  }

  /**
   * A fresh in-process duplex mux pair, both admitting RELAY_BLOCK_PUSH (as the auth duplex does).
   */
  private void connectLoopback() throws IOException {
    PipedInputStream producerIn = new PipedInputStream(1 << 20);
    PipedInputStream relayIn = new PipedInputStream(1 << 20);
    producerMux =
        new Mux(
            new StreamBearer(producerIn, new PipedOutputStream(relayIn)),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            PUSH_PROTOCOLS);
    relayMux =
        new Mux(
            new StreamBearer(relayIn, new PipedOutputStream(producerIn)),
            Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
            PUSH_PROTOCOLS);
    producerMux.start();
    relayMux.start();
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_199_relay_push_egress_bodyhash_healing.class.getResourceAsStream(
            "/leios/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing /leios/" + name);
      }
      return in.readAllBytes();
    }
  }

  /**
   * A {@link RelayBlockPushClient.BlockSource} that offers exactly one (header, block) pair then
   * goes quiet (empty on every subsequent poll) — enough to drive one push through {@link
   * RelayBlockPushClient#run()}.
   */
  private static RelayBlockPushClient.BlockSource singleShot(byte[] header, byte[] block) {
    return new RelayBlockPushClient.BlockSource() {
      private final AtomicBoolean served = new AtomicBoolean(false);

      @Override
      public long currentVersion() {
        return served.get() ? 1 : 0;
      }

      @Override
      public Optional<Next> awaitNext(long lastVersion, Duration timeout) {
        if (lastVersion < 1 && served.compareAndSet(false, true)) {
          return Optional.of(new Next(1, header, block));
        }
        return Optional.empty(); // no further forges — the test only drives one push
      }
    };
  }

  /**
   * Push one (header, block) pair through the real client and return the {@code block} bytes the
   * relay-side responder decoded off the wire.
   */
  private byte[] pushAndCapture(byte[] header, byte[] block) throws IOException {
    connectLoopback();
    RelayBlockPushClient.BlockSource source = singleShot(header, block);
    RelayBlockPushClient client =
        new RelayBlockPushClient(
            producerMux.channel(MiniProtocolId.RELAY_BLOCK_PUSH), source, running::get);
    Thread.ofVirtual().start(client::run);

    MuxChannel responder = relayMux.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH);
    RelayBlockPush.Request request = responder.receive(RelayBlockPush::decodeRequest);
    assertInstanceOf(RelayBlockPush.Request.Push.class, request, "expected a msgPushBlock");
    RelayBlockPush.Request.Push push = (RelayBlockPush.Request.Push) request;
    assertArrayEquals(header, push.header(), "the ns8Header is forwarded untouched by the fix");
    responder.send(RelayBlockPush.ack(true));
    return push.block();
  }

  // ---- red→green: the definite-committed, wire-reframed-indefinite class (block 67555) ----------

  /**
   * THE FIX: a definite-committed non-segregated Dijkstra body whose wire tx-array was corrupted to
   * indefinite (block 67555's class) is healed to the header-committed (definite) framing before it
   * reaches the wire — identical to what {@code BlockFetchServer#serveRange} already does. Pre-fix,
   * the push client forwarded the corrupted bytes verbatim.
   */
  @Test
  @Timeout(15)
  void relayPushEgressHealsCorruptedNonSegDijkstraBody() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("rb-67555-dijkstra-nonseg-330tx.cbor"));
    byte[] header = {(byte) 0xF6}; // opaque placeholder ns8Header — the client never decodes it
    byte[] pushed = pushAndCapture(header, bare);

    byte[] expected = BlockView.canonicalBareBlock(bare);
    assertArrayEquals(
        expected, pushed, "the pushed body is healed to the header-committed (definite) framing");
    assertFalse(
        Arrays.equals(bare, pushed),
        "sanity: the raw wire fixture really was corrupted (reframed indefinite) — the fix changed"
            + " something");
    // And the healed body actually hashes to the block's own committed header (round-trip).
    BlockView pushedView = BlockView.decode(pushed);
    assertArrayEquals(
        pushedView.header().bodyHash(),
        pushedView.computedBodyHash(),
        "the pushed block's body now hashes to its own header");
    assertArrayEquals(
        BlockView.decode(bare).header().headerHash(),
        pushedView.header().headerHash(),
        "healing must not change the block's identity");
  }

  // ---- no-op guards: Conway / segregated / already-consistent blocks are byte-identical
  // ----------

  /** Guard: a Conway block's body is untouched by the push egress (byte-identical). */
  @Test
  @Timeout(15)
  void relayPushEgressLeavesConwayBlockByteIdentical() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("blk-17246-conway.cbor"));
    byte[] header = {(byte) 0xF6};
    byte[] pushed = pushAndCapture(header, bare);
    assertArrayEquals(bare, pushed, "a Conway block's body must be forwarded unchanged");
  }

  /** Guard: a segregated (6-segment) Dijkstra ranking block's body is untouched. */
  @Test
  @Timeout(15)
  void relayPushEgressLeavesSegregatedDijkstraBlockByteIdentical() throws IOException {
    byte[] bare = BlockView.unwrapFetchedBlock(resource("rb-81117-dijkstra.cbor"));
    byte[] header = {(byte) 0xF6};
    byte[] pushed = pushAndCapture(header, bare);
    assertArrayEquals(
        bare, pushed, "a segregated Dijkstra ranking block's body must be forwarded unchanged");
  }
}
