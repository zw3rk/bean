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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD106, through the real serve loop: the era arm on the txids a producer pushes to its relay is
 * the one the {@link RelayUpstreamClient.ServeSpec} era supplier names. The earlier test only read
 * {@code ServeSpec.eraIndexOrConway()}; this one fails if the serve loop goes back to a fixed
 * Conway tag.
 */
final class Regression_zd106_serve_loop_tags_pushed_txs_with_the_live_era {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L;
  private static final Set<Integer> PRE_AUTH =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number());
  private static final byte[] TX_ID = new byte[32];

  static {
    Arrays.fill(TX_ID, (byte) 0x5a);
  }

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private static final class EmptyChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.contains(Point.ORIGIN) ? Optional.of(Point.ORIGIN) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /**
   * Runs a producer against a fake relay, asks it for one txid and returns the raw ReplyTxIds
   * bytes. The producer's serve spec carries {@code era} (null: the legacy constructor).
   */
  private static byte[] pushedTxIdsFrame(IntSupplier era) throws Exception {
    byte[] coldSecret = seed(0x11);
    byte[] authSecret = seed(0x22);
    RelayAuthCert cert =
        RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);
    TxProvider provider =
        (fromIndex, max) ->
            fromIndex == 0
                ? List.of(new TxProvider.Entry(TX_ID, 4, new byte[] {(byte) 0x80}))
                : List.of();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {}
        };
    AtomicBoolean running = new AtomicBoolean(true);
    Thread producer = null;
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      N2nDuplex.TxSide side = new N2nDuplex.TxSide(provider, consumer);
      RelayUpstreamClient.ServeSpec spec =
          era == null
              ? new RelayUpstreamClient.ServeSpec(
                  "localhost", listener.getLocalPort(), MAGIC, authSecret, cert,
                  new EmptyChainReader(), side, running::get, 50,
                  com.zw3rk.bean.node.DiffusionObserver.NOOP, null, null, null)
              : new RelayUpstreamClient.ServeSpec(
                  "localhost", listener.getLocalPort(), MAGIC, authSecret, cert,
                  new EmptyChainReader(), side, running::get, 50,
                  com.zw3rk.bean.node.DiffusionObserver.NOOP, null, null, null, era);
      producer = Thread.ofVirtual().start(() -> RelayUpstreamClient.serve(spec));
      try (Socket socket = listener.accept()) {
        Mux relay =
            new Mux(
                new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                PRE_AUTH);
        relay.start();
        HandshakeResult hs =
            HandshakeServer.respond(relay.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, hs);
        assertTrue(
            RelayAuth.challengeAndVerify(
                relay.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                Ed25519.derivePublicKey(coldSecret),
                MAGIC),
            "the producer must authenticate");
        // Promote exactly as the production relay does, then speak TxSubmission2 as the consumer.
        relay.allowedProtocols(RelayUpstreamProtocols.PROTOCOLS);
        N2nResponders.startKeepAlive(relay);
        new KeepAliveClient(relay.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(10))
            .probe(0x1234);
        var txsub = relay.responderChannel(MiniProtocolId.TX_SUBMISSION2);
        assertInstanceOf(
            TxSubmission2Message.Init.class, txsub.receive(TxSubmission2::decode));
        txsub.send(TxSubmission2.encode(new TxSubmission2Message.RequestTxIds(true, 0, 1)));
        byte[] frame = txsub.receiveItem(Duration.ofSeconds(15).toNanos());
        relay.close();
        return frame;
      }
    } finally {
      running.set(false);
      if (producer != null) {
        producer.interrupt();
        producer.join(5_000);
      }
    }
  }

  /** The wire form of a txid under era arm {@code era}: {@code [era, bstr32]}. */
  private static byte[] eraArm(int era) {
    byte[] arm = new byte[4 + TX_ID.length];
    arm[0] = (byte) 0x82;
    arm[1] = (byte) era;
    arm[2] = (byte) 0x58;
    arm[3] = (byte) 0x20;
    System.arraycopy(TX_ID, 0, arm, 4, TX_ID.length);
    return arm;
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        return true;
      }
    }
    return false;
  }

  /** (-) A Dijkstra era supplier tags the pushed txid with the Dijkstra arm, not Conway. */
  @Test
  @Timeout(60)
  void theServeLoopTagsPushedTxIdsWithTheSuppliedEra() throws Exception {
    byte[] frame = pushedTxIdsFrame(() -> TxSubmission2.DIJKSTRA_ERA);
    assertTrue(contains(frame, eraArm(TxSubmission2.DIJKSTRA_ERA)), "no Dijkstra arm in frame");
    assertFalse(contains(frame, eraArm(TxSubmission2.CONWAY_ERA)), "txid is still Conway-tagged");
  }

  /** (+) Without a supplier the legacy Conway arm is kept. */
  @Test
  @Timeout(60)
  void withoutASupplierThePushedTxIdIsConwayTagged() throws Exception {
    byte[] frame = pushedTxIdsFrame(null);
    assertTrue(contains(frame, eraArm(TxSubmission2.CONWAY_ERA)), "no Conway arm in frame");
    assertFalse(contains(frame, eraArm(TxSubmission2.DIJKSTRA_ERA)));
  }
}
