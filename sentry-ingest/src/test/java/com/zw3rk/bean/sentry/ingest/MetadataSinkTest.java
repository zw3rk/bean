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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MetadataSinkTest {

  private static SentryEvent event(long seq) {
    byte[] id = new byte[32];
    id[31] = (byte) seq;
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-" + seq,
        "s",
        "b",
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
        "v",
        new SentryPayload.TxIdSeen(id, 10, "n2n", true));
  }

  @Test
  void compositeFansOutToJsonlAndCborLog(@TempDir Path dir) throws IOException {
    Path jsonl = dir.resolve("events.jsonl");
    Path cborLog = dir.resolve("events.cbor.log");
    try (MetadataSink sink =
        new CompositeMetadataSink(new JsonlMetadataSink(jsonl), new CborLogMetadataSink(cborLog))) {
      sink.accept(event(0));
      sink.accept(event(1));
      sink.flush();

      assertEquals(2, Files.readAllLines(jsonl).size(), "human JSONL feed");
      assertTrue(Files.readAllLines(jsonl).get(0).contains("\"event_kind\":\"tx_id_seen\""));

      List<SentryEvent> replayed = new ArrayList<>();
      assertEquals(2, CborEventLog.replay(cborLog, replayed::add), "machine CBOR feed");
      assertEquals("ev-0", replayed.get(0).eventId());
      assertEquals(1, replayed.get(1).eventSeq());
    }
  }

  @Test
  void compositeCloseAttemptsAllSinksWhenOneCloseFails() {
    RecordingSink first = new RecordingSink(true);
    RecordingSink second = new RecordingSink(false);
    RecordingSink third = new RecordingSink(true);
    CompositeMetadataSink sink = new CompositeMetadataSink(first, second, third);

    RuntimeException failure = assertThrows(RuntimeException.class, sink::close);

    assertEquals("close-failed", failure.getMessage());
    assertEquals(1, failure.getSuppressed().length);
    assertEquals("close-failed", failure.getSuppressed()[0].getMessage());
    assertTrue(first.closed, "first sink closed");
    assertTrue(second.closed, "later sink still closed after earlier failure");
    assertTrue(third.closed, "all sinks attempted");
  }

  private static final class RecordingSink implements MetadataSink {
    private final boolean failClose;
    private boolean closed;

    private RecordingSink(boolean failClose) {
      this.failClose = failClose;
    }

    @Override
    public void accept(SentryEvent event) {}

    @Override
    public void flush() {}

    @Override
    public void close() {
      closed = true;
      if (failClose) {
        throw new RuntimeException("close-failed");
      }
    }
  }
}
