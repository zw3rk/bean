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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.net.InetAddress;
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
    return dialAndServe(port, MAGIC, authSecret, cert, db);
  }

  /** Dial the relay's upstream port, handshake, run the auth responder, and serve {@code db}. */
  private static Mux dialAndServe(
      int port, long magic, byte[] authSecret, RelayAuthCert cert, ChainDb db) {
    // Dial with the upstream protocol set so the bean-custom RELAY_UPSTREAM_AUTH id is accepted.
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic));
    // The relay is the auth initiator; we (the producer) respond on the responder channel.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    magic);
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
  @Timeout(30)
  void leiosMagic164ProducerDialInIsFollowed(@TempDir Path dir) throws Exception {
    long leiosMagic = 164L;
    RelayAuthCert leiosCert =
        RelayAuthCert.issue(
            coldSecret, Ed25519.derivePublicKey(authSecret), 0, leiosMagic, EXPIRES);
    int k = 5;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("leios-up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(producerDb, chain);

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, leiosMagic, coldVKey, window, null, running::get)) {
      listener.start();

      Mux producer = dialAndServe(listener.port(), leiosMagic, authSecret, leiosCert, producerDb);
      await(() -> window.headerCount() == k, 20_000);

      Blk tip = chain.get(k - 1);
      assertEquals(
          tip.blockNo(), window.tip().blockNo(), "magic-164 relay followed the dialing producer");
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
  @Timeout(30)
  void anUnauthenticatedOverCapDialInDoesNotPreemptTheAuthenticatedIncumbent(@TempDir Path dir)
      throws Exception {
    // RELAY-7 (newest-wins) makes preemption AUTH-GATED: only a newly AUTHENTICATED dial-in may
    // displace the incumbent that holds the sole serve slot. This asserts the security half — an
    // over-cap dial-in that never authenticates is dropped WITHOUT displacing the followed
    // incumbent, so preemption is never a hijack lever. (It replaces the pre-RELAY-7 assertion that
    // every over-cap dial-in is instant-closed at accept: a genuine re-dial must now be allowed to
    // authenticate, so it can no longer be closed before it has a chance to prove itself — the
    // companion Regression_relay7_authenticated_redial_preempts_frozen_holder covers that path.)
    int k = 5;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(producerDb, chain);

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get, 1)) {
      listener.handshakeAuthTimeoutMillis(1_000); // a silent challenger times out fast
      listener.start();

      // The authenticated incumbent holds the single serve slot and is followed to its tip.
      Mux incumbent = dialAndServe(listener.port(), authSecret, cert, producerDb);
      await(() -> window.headerCount() == k, 20_000);
      await(() -> listener.availableAdmissionPermits() == 0, 5_000);

      // A raw over-cap dial-in becomes a challenger but never authenticates ⇒ dropped without
      // preempting the incumbent (it must not even reach the preemption path).
      try (Socket silent = new Socket("localhost", listener.port())) {
        silent.setSoTimeout(5_000);
        assertEquals(
            -1,
            silent.getInputStream().read(),
            "an over-cap dial-in that never authenticates is dropped, not admitted");
      }

      // The incumbent still owns the slot and its followed chain is intact — never displaced.
      await(() -> listener.activeUpstreamConnections() == 1, 5_000);
      assertEquals(
          0, listener.availableAdmissionPermits(), "the incumbent still holds the sole serve slot");
      assertEquals(
          chain.get(k - 1).blockNo(),
          window.tip().blockNo(),
          "the authenticated incumbent was never preempted by the unauthenticated dial-in");

      running.set(false);
      incumbent.close();
    }
    producerDb.close();
  }

  @Test
  void perSourceCapBlocksAConcentratedPreAuthFloodButNotOtherSources() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(
            0, MAGIC, coldVKey, window, null, running::get, 2, RelayAuth.Policy.defaults(), 1)) {
      InetAddress a = InetAddress.getByName("10.0.0.1");
      InetAddress b = InetAddress.getByName("10.0.0.2");

      assertTrue(listener.tryAcquireSource(a), "the first pre-auth slot from a source is admitted");
      assertFalse(
          listener.tryAcquireSource(a), "one source cannot occupy every upstream admission slot");
      assertTrue(listener.tryAcquireSource(b), "a different source still has an admission path");
      listener.releaseSource(a);
      assertTrue(listener.tryAcquireSource(a), "released source slots are reusable");
      running.set(false);
    }
  }

  @Test
  void perSourceCapGroupsIpv6ByTheSlash64Prefix() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(
            0, MAGIC, coldVKey, window, null, running::get, 2, RelayAuth.Policy.defaults(), 1)) {
      InetAddress a = InetAddress.getByName("2001:db8::1");
      InetAddress sameSixtyFour = InetAddress.getByName("2001:db8::dead:beef");
      InetAddress otherSixtyFour = InetAddress.getByName("2001:db8:0:1::1");

      assertTrue(listener.tryAcquireSource(a), "the first source in a /64 is admitted");
      assertFalse(
          listener.tryAcquireSource(sameSixtyFour), "addresses in one /64 share the source cap");
      assertTrue(listener.tryAcquireSource(otherSixtyFour), "a different /64 is independent");
      running.set(false);
    }
  }

  @Test
  @Timeout(15)
  void silentPreAuthDialerIsTimedOutAndReleasesAdmissionSlot() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(
            0, MAGIC, coldVKey, window, null, running::get, 1, RelayAuth.Policy.defaults(), 1)) {
      listener.handshakeAuthTimeoutMillis(1_000);
      listener.start();

      try (Socket first = new Socket("localhost", listener.port())) {
        await(() -> listener.activeUpstreamConnections() == 1, 5_000);
        first.setSoTimeout(5_000);
        assertEquals(
            -1,
            first.getInputStream().read(),
            "a silent pre-auth dialer must be dropped after the handshake/auth timeout");
        await(() -> listener.activeUpstreamConnections() == 0, 5_000);
      }

      try (Socket second = new Socket("localhost", listener.port())) {
        await(() -> listener.activeUpstreamConnections() == 1, 5_000);
        running.set(false);
      }
    }
  }

  @Test
  @Timeout(30)
  void aFollowWithinItsStallDeadlineIsNotPrematurelyReaped(@TempDir Path dir) throws Exception {
    // #155 positive: the carry watchdog must NOT reap a healthy follow before its stall deadline —
    // the followed tip is momentarily frozen at the served chain's tip (a quiet chain), which is
    // normal, not a stall. With a generous deadline the session stays up across several watchdog
    // sample ticks. (CarryStallDetectorTest covers the deterministic advancing-tip-never-stalls
    // property; this asserts the wiring does not false-reap.)
    int k = 4;
    ChainDb producerDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    RelayChainFixtures.seed(producerDb, RelayChainFixtures.chain(k));

    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(0, MAGIC, coldVKey, window, null, running::get)) {
      listener.carryWatchdogIntervalMillis(100); // sample often…
      listener.producerFollowStallDeadlineMillis(10_000); // …but tolerate a long frozen tip
      listener.start();

      Mux producer = dialAndServe(listener.port(), authSecret, cert, producerDb);
      await(() -> window.headerCount() == k, 20_000);

      // Several watchdog sample ticks elapse (≫ the 100 ms interval) but stay well under the 10 s
      // deadline: the healthy, caught-up follow must remain connected.
      Thread.sleep(1_000);
      assertEquals(
          1,
          listener.activeUpstreamConnections(),
          "a caught-up follow within its stall deadline is not reaped");

      running.set(false);
      producer.close();
    }
    producerDb.close();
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
