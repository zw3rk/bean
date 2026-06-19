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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

final class IngestBatchCodecTest {

  private static byte[] hash(int b, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static SentryEvent event(long seq, SentryPayload p) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "id-" + seq,
        "fra-01",
        "boot",
        seq,
        1,
        1,
        0,
        "c",
        "h",
        "k",
        "preview",
        2L,
        "light-body",
        "bean-sentry/0.1",
        p);
  }

  @Test
  void roundTripsEventsAndRawRecords() {
    byte[] e0 =
        SentryEventCodec.encode(event(0, new SentryPayload.TxIdSeen(hash(1, 32), 10, "n2n", true)));
    byte[] e1 =
        SentryEventCodec.encode(
            event(
                1,
                new SentryPayload.TxBodySeen(
                    hash(2, 32), hash(3, 32), 10, VerifyStatus.UNKNOWN, "tx/aa.cbor", "raw")));
    byte[] raw0 = new RawObject(RawObject.Kind.TX, hash(4, 32), hash(5, 64)).toCbor();

    IngestBatch batch =
        new IngestBatch(
            IngestBatch.SCHEMA_VERSION, "fra-01", "boot", List.of(e0, e1), List.of(raw0));
    byte[] wire = IngestBatchCodec.encode(batch);
    IngestBatch decoded = IngestBatchCodec.decode(wire);

    assertEquals("fra-01", decoded.sensorId());
    assertEquals("boot", decoded.sensorBootId());
    assertEquals(2, decoded.eventRecords().size());
    assertEquals(1, decoded.rawRecords().size());
    assertArrayEquals(e0, decoded.eventRecords().get(0));
    assertArrayEquals(raw0, decoded.rawRecords().get(0));
    // The records decode back to their payloads.
    assertEquals("tx_id_seen", SentryEventCodec.decode(decoded.eventRecords().get(0)).eventKind());
    assertEquals(RawObject.Kind.TX, RawObject.fromCbor(decoded.rawRecords().get(0)).kind());
  }

  @Test
  void emptyBatchRoundTrips() {
    IngestBatch batch = new IngestBatch(IngestBatch.SCHEMA_VERSION, "s", "b", List.of(), List.of());
    assertEquals(0, IngestBatchCodec.decode(IngestBatchCodec.encode(batch)).size());
  }

  @Test
  void truncatedBytesThrow() {
    byte[] wire =
        IngestBatchCodec.encode(
            new IngestBatch(1, "s", "b", List.of(new byte[] {1, 2, 3}), List.of()));
    assertThrows(
        RuntimeException.class,
        () -> IngestBatchCodec.decode(Arrays.copyOf(wire, wire.length / 2)));
  }
}
