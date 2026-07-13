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
package com.zw3rk.bean.sentry.agent.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.agent.HttpEventUploader;
import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.protocol.Network;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * SENTRY-1 (2026-07-13 deep review §E): the byte-capped uploader drain must never advance a spool's
 * ack past a record it skipped for size. The buggy drain visited <em>every</em> unacked record and
 * added only those fitting the <em>remaining</em> budget, advancing {@code maxRawSeq} per fitted
 * record — so a large record that did not fit was skipped while a later smaller one advanced the
 * seq past it; the 200-ack then reclaimed the skipped record's segment: shipped never, lost forever,
 * no counter, no log.
 *
 * <p>This backlog is a large record (B) sandwiched between one that fits (A) and a small one (C)
 * that would fit the remaining budget after A. Under a single {@code maxBatchBytes} that admits
 * A but not A+B, the drain must ship every record across cycles with none lost — in particular B
 * must reach the collector, not be acked past.
 */
final class Regression_sentry1_partial_drain_no_loss {

  /** A distinctly-marked raw body so each shipped record is identifiable after upload. */
  private static RawObject body(byte marker, int size) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, marker);
    byte[] sha = new byte[32];
    Arrays.fill(sha, marker);
    return new RawObject(RawObject.Kind.TX, sha, bytes);
  }

  @Test
  @Timeout(30)
  void largeRecordThatDoesNotFitIsNeverAckedPast(@TempDir Path dir) throws IOException {
    // Collect every raw record the collector receives across all drain cycles.
    Set<Byte> shipped = new HashSet<>();
    HttpServer stub = collectingStub(shipped);

    try (SpoolingEventSink sink =
        SpoolingEventSink.open(
            SensorIdentity.boot("test-sensor", Network.PREVIEW, "light-body", "bean-sentry/0.1"),
            SentryClock.systemDefault(),
            dir,
            1 << 20,
            1 << 20,
            1 << 20,
            1 << 20)) {

      // A fits the budget; A+B does not; C would fit the remaining budget after A. The buggy drain
      // skips B and advances the ack over it via C — losing B. maxBatchBytes admits A (~80 KiB) but
      // leaves < B's size (~80 KiB), while C (~1 KiB) still fits.
      sink.publishRawObject(body((byte) 0xA, 80_000));
      sink.publishRawObject(body((byte) 0xB, 80_000));
      sink.publishRawObject(body((byte) 0xC, 1_000));
      sink.flush();

      HttpEventUploader up =
          new HttpEventUploader(
              "http://127.0.0.1:" + stub.getAddress().getPort(),
              "",
              130_000L, // admits A (~80 KiB); A+B (~160 KiB) exceeds it; A+C (~81 KiB) fits
              Duration.ofSeconds(5),
              Duration.ofSeconds(10));

      // Drain to completion across as many cycles as the backlog needs.
      int cycles = 0;
      while (up.drainOnce(sink) > 0) {
        if (++cycles > 10) {
          throw new AssertionError("drain did not terminate — spool wedged");
        }
      }

      assertTrue(shipped.contains((byte) 0xB), "the large record B must not be acked past + lost");
      assertEquals(Set.of((byte) 0xA, (byte) 0xB, (byte) 0xC), shipped, "all three records ship");
    } finally {
      stub.stop(0);
    }
  }

  /** A 200 stub that decodes each posted batch and records every raw body's marker byte. */
  private static HttpServer collectingStub(Set<Byte> shipped) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/ingest/batch",
        ex -> {
          byte[] req = ex.getRequestBody().readAllBytes();
          IngestBatch batch = IngestBatchCodec.decode(req);
          for (byte[] raw : batch.rawRecords()) {
            shipped.add(RawObject.fromCbor(raw).bytes()[0]);
          }
          byte[] resp = "{}".getBytes();
          ex.sendResponseHeaders(200, resp.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(resp);
          }
        });
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    return server;
  }
}
