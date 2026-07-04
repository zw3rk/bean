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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end tests for {@link RelayUpstreamListener} — topology (i): a NAT'd producer DIALS the
 * relay and serves its chain back; the relay authenticates it (option (1) cert) and then follows
 * it. The "producer" is a test routine that dials, handshakes, runs the {@link RelayAuth}
 * responder, and serves a {@link RelayChainFixtures} chain via {@link N2nResponders}.
 */
final class RelayUpstreamListenerTest {

  private static final long MAGIC = 2L; // Preview
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** Dial the relay's upstream port, handshake, run the auth responder, and serve {@code db}. */
  private static Mux dialAndServe(int port, byte[] authSecret, RelayAuthCert cert, ChainDb db) {
    // Dial with the upstream protocol set so the bean-custom RELAY_UPSTREAM_AUTH id is accepted.
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    // The relay is the auth initiator; we (the producer) respond on the responder channel.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    MAGIC);
              } catch (RuntimeException ended) {
                // the relay closed on a failed auth — expected in the negative test
              }
            });
    // Serve our chain (and answer KeepAlive) so the relay can follow.
    N2nResponders.start(mux, new ChainDbChainReader(db), null);
    return mux;
  }

  @Test
  @Timeout(30)
  void anAuthenticatedProducerDialInIsFollowed(@TempDir Path dir) throws Exception {
    int k = 6;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(producerDb, chain);

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      listener.start();

      Mux producer = dialAndServe(listener.port(), authSecret, cert, producerDb);
      await(() -> window.headerCount() == k, 20_000);

      Blk tip = chain.get(k - 1);
      assertEquals(
          tip.blockNo(), window.tip().blockNo(), "the relay followed the dialing producer");
      running.set(false);
      producer.close();
    }
    producerDb.close();
  }

  @Test
  @Timeout(20)
  void aProducerWithACertNotSignedByOurPoolColdKeyIsRejected(@TempDir Path dir) throws Exception {
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    RelayChainFixtures.seed(producerDb, RelayChainFixtures.chain(4));

    // The producer's cert is signed by a DIFFERENT cold key than the one the relay accepts.
    byte[] impostorColdSecret = seed(0x99);
    RelayAuthCert impostorCert =
        RelayAuthCert.issue(
            impostorColdSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      listener.start();

      Mux impostor = dialAndServe(listener.port(), authSecret, impostorCert, producerDb);
      // Give the handshake + auth + a would-be follow time to (not) happen.
      Thread.sleep(1_500);
      assertEquals(0, window.headerCount(), "an un-authorized producer is never followed");
      running.set(false);
      impostor.close();
    }
    producerDb.close();
  }

  @Test
  @Timeout(20)
  void aPreAuthMiniProtocolOtherThanHandshakeOrRelayAuthIsRejected() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      listener.start();

      Mux impostor =
          Mux.connectTcp(
              "localhost", listener.port(), 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
      try {
        impostor
            .channel(MiniProtocolId.CHAIN_SYNC)
            .send(new CborWriter().writeUInt(0).toByteArray());

        assertThrows(
            RuntimeException.class,
            () -> HandshakeClient.negotiate(impostor.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        assertEquals(0, window.headerCount(), "pre-auth protocol traffic is never followed");
      } finally {
        running.set(false);
        impostor.close();
      }
    }
  }

  @Test
  @Timeout(20)
  void overCapUpstreamDialInIsClosedBeforeItCanOccupyASecondServeSlot() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get, 1)) {
      listener.start();

      try (Socket first = new Socket("localhost", listener.port())) {
        await(() -> listener.activeUpstreamConnections() == 1, 5_000);
        try (Socket second = new Socket("localhost", listener.port())) {
          second.setSoTimeout(5_000);
          assertEquals(
              -1,
              second.getInputStream().read(),
              "over-cap upstream dial-in must be closed immediately");
        }
        running.set(false);
      }
    }
  }

  @Test
  @Timeout(20)
  void aColdVKeyMustBe32Bytes(@TempDir Path dir) {
    WindowedChainReader window = new WindowedChainReader(10, 10);
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> new RelayUpstreamListener(0, MAGIC, new byte[16], window, null, () -> true));
    assertTrue(true);
  }
}
