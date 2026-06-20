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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SpoolingEventSinkTest {

  private static byte[] b(int v, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) v);
    return out;
  }

  private SpoolingEventSink open(Path dir) {
    return SpoolingEventSink.open(
        SensorIdentity.boot("test-sensor", Network.PREVIEW, "light-body", "test"),
        SentryClock.systemDefault(),
        dir,
        4096,
        1 << 20,
        1 << 16,
        1 << 20);
  }

  @Test
  void eventsAndRawObjectsLandInSeparateSpoolsAndRoundTrip(@TempDir Path dir) {
    PeerContext peer = PeerContext.forPeer("preview", "1.2.3.4", 3001, 2, new byte[] {9}, "k1");
    try (SpoolingEventSink sink = open(dir)) {
      sink.publish(new SentryPayload.TxIdSeen(b(0xAB, 32), 100, "n2n_tx_submission", true), peer);
      sink.publish(new SentryPayload.TxIdSeen(b(0xCD, 32), 200, "n2n_tx_submission", false), peer);
      String ref =
          sink.publishRawObject(new RawObject(RawObject.Kind.TX, b(0x22, 32), b(0x33, 64)));
      assertTrue(ref.startsWith("local-spool://tx/"));
      sink.flush();

      List<SentryEvent> events = new ArrayList<>();
      sink.eventSpool().replayUnacked((seq, r) -> events.add(SentryEventCodec.decode(r)));
      assertEquals(2, events.size());
      assertEquals("tx_id_seen", events.get(0).eventKind());
      assertEquals(peer.peerIdHmac(), events.get(0).peerIdHmac());
      assertEquals("test-sensor", events.get(0).sensorId());
      // eventSeq is a contiguous per-sensor counter (gap detection on the central side).
      assertEquals(0, events.get(0).eventSeq());
      assertEquals(1, events.get(1).eventSeq());

      List<RawObject> raws = new ArrayList<>();
      sink.rawSpool().replayUnacked((seq, r) -> raws.add(RawObject.fromCbor(r)));
      assertEquals(1, raws.size());
      assertArrayEquals(b(0x33, 64), raws.get(0).bytes());
      assertEquals(RawObject.Kind.TX, raws.get(0).kind());
    }
  }

  @Test
  void eventsAreTaggedWithTheirConnectionsNetwork(@TempDir Path dir) {
    // Multi-network: one sensor, two connections on different networks → one shared spool, but each
    // event carries its OWN connection's network (not the sensor identity's). A sensor-local event
    // (PeerContext.NONE) falls back to the identity. (lode/plan/bean-sentry-multi-network.md)
    PeerContext preview = PeerContext.forPeer("preview", "1.2.3.4", 3001, 2, new byte[] {9}, "k");
    PeerContext preprod = PeerContext.forPeer("preprod", "5.6.7.8", 3001, 1, new byte[] {9}, "k");
    try (SpoolingEventSink sink = open(dir)) { // the identity is PREVIEW (magic 2)
      sink.publish(new SentryPayload.TxIdSeen(b(0xAB, 32), 1, "n2n", true), preview);
      sink.publish(new SentryPayload.TxIdSeen(b(0xCD, 32), 2, "n2n", true), preprod);
      sink.publish(new SentryPayload.TxIdSeen(b(0xEF, 32), 3, "n2n", true), PeerContext.NONE);
      sink.flush();

      List<SentryEvent> events = new ArrayList<>();
      sink.eventSpool().replayUnacked((seq, r) -> events.add(SentryEventCodec.decode(r)));
      assertEquals("preview", events.get(0).network());
      assertEquals(2L, events.get(0).networkMagic());
      assertEquals("preprod", events.get(1).network(), "preprod connection ⇒ preprod event");
      assertEquals(1L, events.get(1).networkMagic());
      assertEquals("preview", events.get(2).network(), "local event ⇒ identity's network");
    }
  }

  @Test
  void rawBodiesDropWhenRawSpoolFullButEventsKeepFlowing(@TempDir Path dir) {
    // Tiny raw spool, roomy event spool: bodies shed first, ids/headers survive (design §6.2).
    PeerContext peer = PeerContext.NONE;
    SensorIdentity id = SensorIdentity.boot("s", Network.PREVIEW, "light-body", "t");
    try (SpoolingEventSink sink =
        SpoolingEventSink.open(id, SentryClock.systemDefault(), dir, 4096, 1 << 20, 200, 200)) {
      for (int i = 0; i < 20; i++) {
        sink.publish(new SentryPayload.TxIdSeen(b(i, 32), 10, "n2n", false), peer);
        sink.publishRawObject(new RawObject(RawObject.Kind.TX, b(i, 32), b(i, 120)));
      }
      sink.flush();
      List<SentryEvent> events = new ArrayList<>();
      sink.eventSpool().replayUnacked((seq, r) -> events.add(SentryEventCodec.decode(r)));
      assertEquals(20, events.size(), "every id event must survive");
      assertTrue(sink.droppedCount() > 0, "some raw bodies must have been shed under pressure");
    }
  }
}
