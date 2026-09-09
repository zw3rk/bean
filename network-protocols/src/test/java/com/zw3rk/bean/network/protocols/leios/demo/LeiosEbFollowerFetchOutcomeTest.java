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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The targeted closure fetch must be <b>self-diagnosing</b> (2026-08-30T00:28Z incident): when a
 * certified EB's closure is conceded, the log must say per attempt WHICH source was dialled and HOW
 * it failed. The forensic review found the bare count ("could not be obtained after 3 targeted
 * fetch attempts") could not separate transient connectivity, a timing squeeze, and a fetch-path
 * defect. These pins prove {@link LeiosEbFollower#fetchClosureOutcome} reports a DISTINGUISHABLE
 * {@link ClosureFetchOutcome} for each failure mode — and stays behaviour-identical to the boolean
 * {@link LeiosEbFollower#fetchClosure} the fold path already relied on.
 */
final class LeiosEbFollowerFetchOutcomeTest {

  private static final long MAGIC = 164;

  /** Short reply deadline so the deliberate no-reply cases fail in milliseconds, not 10 s. */
  private static final long SHORT_REPLY_TIMEOUT_NANOS = 300_000_000L;

  // ---------------------------------------------------------------------------------------------
  // Harness: one accept-loop TCP upstream over a scripted DemoLeiosFetchServer.Store
  // ---------------------------------------------------------------------------------------------

  private static final class Upstream implements AutoCloseable {
    private final ServerSocket listener;
    private final long serverMagic;
    private final DemoLeiosFetchServer.Store store;
    private volatile boolean running = true;

    Upstream(long serverMagic, DemoLeiosFetchServer.Store store) throws IOException {
      this.serverMagic = serverMagic;
      this.store = store;
      this.listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
      Thread.ofVirtual()
          .name("outcome-test-upstream")
          .start(
              () -> {
                while (running) {
                  try {
                    Socket s = listener.accept();
                    Thread.ofVirtual().start(() -> serveOne(s));
                  } catch (IOException closed) {
                    return;
                  }
                }
              });
    }

    int port() {
      return listener.getLocalPort();
    }

    private void serveOne(Socket s) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), serverMagic);
        new DemoLeiosFetchServer(mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), store)
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over — the accept loop keeps serving new dials
      }
    }

    @Override
    public void close() throws IOException {
      running = false;
      listener.close();
    }
  }

  private static DemoLeiosFetchServer.Store storeOf(LeiosRelayStore backing) {
    return new DemoLeiosFetchServer.Store() {
      @Override
      public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
        return backing.block(p);
      }

      @Override
      public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
        return backing.txs(p, bitmaps);
      }
    };
  }

  private static List<byte[]> bodies(int count, int seed) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) seed, 0x5a});
    }
    return out;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> txs) {
    return new DemoLeiosFetch.Block(
        txs.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  /** A loopback port with nothing listening on it (bound once, then closed). */
  private static int deadPort() throws IOException {
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return s.getLocalPort();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Pins: one distinguishable outcome per failure mode
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) a full serve is SERVED, and the boolean form still says true")
  void servedOk() throws Exception {
    List<byte[]> txs = bodies(2, 1);
    DemoLeiosFetch.Block eb = ebOver(txs);
    DemoPoint point = new DemoPoint(1581003, eb.computeEbHash());
    LeiosRelayStore serving = new LeiosRelayStore();
    serving.putEb(point, eb);
    serving.putTxs(point, txs);
    LeiosRelayStore local = new LeiosRelayStore();
    try (Upstream up = new Upstream(MAGIC, storeOf(serving))) {
      assertEquals(
          ClosureFetchOutcome.SERVED,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1", up.port(), MAGIC, point, local, SHORT_REPLY_TIMEOUT_NANOS));
      assertTrue(local.hasTxs(point), "the closure was deposited at the populate point");
      assertTrue(
          LeiosEbFollower.fetchClosure(
              "127.0.0.1", up.port(), MAGIC, point, local, SHORT_REPLY_TIMEOUT_NANOS),
          "boolean parity: held afterwards is true");
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a closure already held is ALREADY_HELD without any dial")
  void alreadyHeld() throws Exception {
    List<byte[]> txs = bodies(1, 2);
    DemoLeiosFetch.Block eb = ebOver(txs);
    DemoPoint point = new DemoPoint(1581004, eb.computeEbHash());
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(point, eb);
    local.putTxs(point, txs);
    // The dead port proves no dial happens: dialling it would fail, not report held.
    assertEquals(
        ClosureFetchOutcome.ALREADY_HELD,
        LeiosEbFollower.fetchClosureOutcome(
            "127.0.0.1", deadPort(), MAGIC, point, local, SHORT_REPLY_TIMEOUT_NANOS));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) nothing listening is CONNECT_FAILED — transient connectivity, named")
  void connectFailed() throws Exception {
    DemoPoint point = new DemoPoint(1581005, new byte[32]);
    assertEquals(
        ClosureFetchOutcome.CONNECT_FAILED,
        LeiosEbFollower.fetchClosureOutcome(
            "127.0.0.1",
            deadPort(),
            MAGIC,
            point,
            new LeiosRelayStore(),
            SHORT_REPLY_TIMEOUT_NANOS));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a magic mismatch is HANDSHAKE_REJECTED, not a generic miss")
  void handshakeRejected() throws Exception {
    DemoPoint point = new DemoPoint(1581006, new byte[32]);
    try (Upstream up = new Upstream(MAGIC + 1, storeOf(new LeiosRelayStore()))) {
      assertEquals(
          ClosureFetchOutcome.HANDSHAKE_REJECTED,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1",
              up.port(),
              MAGIC,
              point,
              new LeiosRelayStore(),
              SHORT_REPLY_TIMEOUT_NANOS));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a peer that never answers the EB-body request is NO_EB_REPLY (bounded)")
  void noEbReply() throws Exception {
    // #126 skip semantics: a responder missing the EB body sends NOTHING — the bounded wait is the
    // only signal, and it must be reported as NO_EB_REPLY, not folded into a bare false.
    DemoPoint point = new DemoPoint(1581007, new byte[32]);
    try (Upstream up = new Upstream(MAGIC, storeOf(new LeiosRelayStore()))) {
      assertEquals(
          ClosureFetchOutcome.NO_EB_REPLY,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1",
              up.port(),
              MAGIC,
              point,
              new LeiosRelayStore(),
              SHORT_REPLY_TIMEOUT_NANOS));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an EB body that fails hash verification is EB_MISMATCH")
  void ebMismatch() throws Exception {
    // The server answers the requested point with a DIFFERENT EB — corrupt or mispaired data.
    List<byte[]> txs = bodies(1, 3);
    DemoLeiosFetch.Block wrongEb = ebOver(txs);
    DemoPoint asked = new DemoPoint(1581008, new byte[32]); // not wrongEb's hash
    DemoLeiosFetchServer.Store lying =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return Optional.of(wrongEb);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            return List.of();
          }
        };
    try (Upstream up = new Upstream(MAGIC, lying)) {
      assertEquals(
          ClosureFetchOutcome.EB_MISMATCH,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1",
              up.port(),
              MAGIC,
              asked,
              new LeiosRelayStore(),
              SHORT_REPLY_TIMEOUT_NANOS));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an EMPTY EB body under a non-matching hash is EB_ABSENT, not EB_MISMATCH")
  void ebAbsentSentinel() throws Exception {
    // The magic-164 prototype says "I do not hold this EB" by serving an EB body with ZERO
    // references rather than by sending nothing, so the wire carries a well-formed reply whose hash
    // is Blake2b256(0xa0) on every peer and every slot. Reporting that as EB_MISMATCH conflated the
    // routine negative with a corrupt one; it must classify as EB_ABSENT so exhaustion counts one
    // event instead of two, and so the source stays on the ladder.
    DemoLeiosFetch.Block empty = new DemoLeiosFetch.Block(List.of());
    DemoPoint asked = new DemoPoint(1581010, new byte[32]); // not the empty EB's hash
    DemoLeiosFetchServer.Store absent =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return Optional.of(empty);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            return List.of();
          }
        };
    try (Upstream up = new Upstream(MAGIC, absent)) {
      assertEquals(
          ClosureFetchOutcome.EB_ABSENT,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1",
              up.port(),
              MAGIC,
              asked,
              new LeiosRelayStore(),
              SHORT_REPLY_TIMEOUT_NANOS));
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the empty-EB sentinel hashes to the value measured on every magic-164 peer")
  void emptyEbSentinelHash() {
    // Pins the identification itself: 148 of 148 live "absent" answers carried this hash. If the
    // prototype ever changes its sentinel, this fails rather than silently reclassifying every
    // absent reply as a corrupt one.
    assertEquals(
        "d36a2619a672",
        HexFormat.of().formatHex(new DemoLeiosFetch.Block(List.of()).computeEbHash()).substring(0, 12));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a peer that answered but cannot complete the closure is CLOSURE_INCOMPLETE")
  void closureIncomplete() throws Exception {
    // The peer HOLDS the EB body but serves empty tx replies — it answered, it just does not have
    // (or will not give) the closure. This is the "peer answered but did not have it" bucket.
    List<byte[]> txs = bodies(2, 4);
    DemoLeiosFetch.Block eb = ebOver(txs);
    DemoPoint point = new DemoPoint(1581009, eb.computeEbHash());
    LeiosRelayStore backing = new LeiosRelayStore();
    backing.putEb(point, eb);
    DemoLeiosFetchServer.Store bodyOnly =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return backing.block(p);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            return List.of(); // answers, with nothing in it
          }
        };
    LeiosRelayStore local = new LeiosRelayStore();
    try (Upstream up = new Upstream(MAGIC, bodyOnly)) {
      assertEquals(
          ClosureFetchOutcome.CLOSURE_INCOMPLETE,
          LeiosEbFollower.fetchClosureOutcome(
              "127.0.0.1", up.port(), MAGIC, point, local, SHORT_REPLY_TIMEOUT_NANOS));
      assertFalse(local.hasTxs(point), "an incomplete closure is never deposited");
      assertFalse(
          LeiosEbFollower.fetchClosure(
              "127.0.0.1", up.port(), MAGIC, point, local, SHORT_REPLY_TIMEOUT_NANOS),
          "boolean parity: not held afterwards is false");
    }
  }

  @Test
  @DisplayName("(+) held() marks exactly the two success outcomes")
  void heldCoversExactlyTheSuccesses() {
    for (ClosureFetchOutcome outcome : ClosureFetchOutcome.values()) {
      assertEquals(
          outcome == ClosureFetchOutcome.ALREADY_HELD || outcome == ClosureFetchOutcome.SERVED,
          outcome.held(),
          outcome.name());
    }
  }
}
