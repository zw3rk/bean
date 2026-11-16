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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC82: a legal N2N-11 version-QUERY probe is answered with {@code MsgQueryReply}, and upstream
 * ends that exchange with a query result, not an error ({@code handshakeServerPeer},
 * ouroboros-network 1.2.0.0 {@code framework/.../Handshake/Server.hs:38-40}). bean answered
 * correctly on the wire but recorded a {@code HANDSHAKE_REFUSED} violation against the prober,
 * making an honest peer (cardano-cli, a monitoring probe) de-peerable.
 */
final class Regression_hc82_handshake_query_probe_is_not_a_violation {

  private static final long MAGIC = 2L;

  private static ChainReader emptyReader() {
    Tip tip = new Tip(Point.ORIGIN, 0);
    return new ChainReader() {
      @Override
      public Tip tip() {
        return tip;
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static byte[] queryProposal(long magic) {
    VersionData self = new VersionData(magic, true, Handshake.PEER_SHARING_DISABLED, true);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // MsgProposeVersions
    int min = Handshake.MIN_VERSION;
    int max = HandshakeClient.MAX_VERSION;
    w.writeMapHeader(max - min + 1);
    for (int v = min; v <= max; v++) {
      w.writeUInt(v);
      Handshake.writeVersionData(w, v, self);
    }
    return w.toByteArray();
  }

  /**
   * Wait (bounded by {@code within}) until the relay has finished the handshake and recorded what
   * it records. The (+) test waits long enough for a loaded 2-vCPU runner to schedule the relay's
   * thread; the (−) test only needs the short bound, since waiting longer can only find more.
   */
  private static void settle(List<ProtocolViolation> recorded, int expected, Duration within)
      throws Exception {
    long deadline = System.nanoTime() + within.toNanos();
    while (recorded.size() < expected && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    Thread.sleep(200); // and a margin for anything recorded late
  }

  /** (−) A query probe leaves no violation record. */
  @Test
  @Timeout(20)
  void aQueryProbeIsNotRecordedAsAViolation() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        MuxChannel handshake = mux.channel(MiniProtocolId.HANDSHAKE);
        handshake.send(queryProposal(MAGIC));
        long tag =
            handshake.receive(
                r -> {
                  r.readArrayHeader();
                  long t = r.readUInt();
                  r.skipValue();
                  return t;
                },
                5_000_000_000L);
        assertEquals(3, tag, "MsgQueryReply on the wire");
        settle(recorded, 1, Duration.ofSeconds(2));
        mux.close();
      }
    }
    assertEquals(List.of(), recorded, "a query probe is not a peer fault");
  }

  /** (+) A genuine refusal (a foreign magic) is still recorded as HANDSHAKE_REFUSED. */
  @Test
  @Timeout(20)
  void aForeignMagicIsStillRecorded() throws Exception {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    try (RelayServer relay = LoopbackBind.relay(MAGIC, emptyReader())) {
      relay.violationLog(ProtocolViolationLog.counting(recorded::add));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Refused.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 42L));
        settle(recorded, 1, Duration.ofSeconds(15));
        mux.close();
      }
    }
    assertTrue(
        recorded.stream().anyMatch(v -> v.type() == ProtocolViolationType.HANDSHAKE_REFUSED),
        "got " + recorded);
  }
}
