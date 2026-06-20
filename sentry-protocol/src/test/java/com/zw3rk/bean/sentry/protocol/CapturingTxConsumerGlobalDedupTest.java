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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** GLOBAL_DEDUP wired into the capture seam (C1e): bloom gates the fetch; bodies route to R2. */
final class CapturingTxConsumerGlobalDedupTest {

  private static byte[] txId(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  /** A minimal decodable tx ([item, …]) so TxId.cardanoTxIdOrEmpty returns a non-empty id. */
  private static byte[] decodableTx() {
    return new CborWriter().writeArrayHeader(2).writeUInt(42).writeArrayHeader(0).toByteArray();
  }

  private CapturingTxConsumer consumer(
      CollectingSentryEventSink sink, KnownSet known, BodyCaptureCoordinator body) {
    return new CapturingTxConsumer(
        sink,
        PeerContext.NONE,
        CapturePolicy.globalDedup(),
        new SeenCache(4096),
        false,
        "preview",
        known,
        body);
  }

  private static long count(CollectingSentryEventSink sink, String kind) {
    return sink.payloads.stream().filter(p -> p.eventKind().equals(kind)).count();
  }

  @Test
  void bloomHitSkipsTheBodyFetch_butStillEmitsTheId() {
    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    KnownSet known = new KnownSet();
    known.update("preview", BloomFilter.builder(1 << 16, 7, 1L).add(txId(0xAA)).build());
    try (BodyCaptureCoordinator body =
        new BodyCaptureCoordinator(new StubCoordinatorClient(), 256, 64)) {
      CapturingTxConsumer c = consumer(sink, known, body);

      // Known to the fleet → tell the server we "have" it (skip the body request).
      assertTrue(c.hasTx(txId(0xAA)), "bloom hit ⇒ do not fetch the body");
      // New → request the body.
      assertFalse(c.hasTx(txId(0xBB)), "bloom miss ⇒ fetch the body");

      assertEquals(2, count(sink, "tx_id_seen"), "every announced id is emitted regardless");
    }
  }

  @Test
  void decodableBodyRoutesToTheCoordinator_undecodableFallsBackToSpool() {
    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    StubCoordinatorClient stub = new StubCoordinatorClient();
    try (BodyCaptureCoordinator body = new BodyCaptureCoordinator(stub, 256, 64)) {
      CapturingTxConsumer c = consumer(sink, new KnownSet(), body);

      c.receive(decodableTx()); // → coordinator (claim + R2 PUT), NOT the ingest spool
      assertEquals(1, body.drainBatch());
      assertEquals(1, body.uploadedCount(), "unique body uploaded to R2 once");
      assertEquals(0, sink.rawObjects.size(), "decodable body did NOT go to the ingest spool");

      c.receive(new byte[] {0x09, 0x09, 0x09}); // garbage → undecodable → spool fallback (no throw)
      assertEquals(1, sink.rawObjects.size(), "undecodable body still captured via the ingest");

      assertEquals(2, count(sink, "tx_body_seen"), "both bodies' metadata emitted");
      SentryPayload.TxBodySeen first = (SentryPayload.TxBodySeen) sink.payloads.get(0);
      assertTrue(first.rawObjectKey().startsWith("raw/preview/tx/"), first.rawObjectKey());
    }
  }
}
