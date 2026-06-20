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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.protocol.Network;
import com.zw3rk.bean.sentry.protocol.PeerContext;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class HttpEventUploaderTest {

  private static byte[] b(int v, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) v);
    return out;
  }

  private SpoolingEventSink sinkWith3Records(Path dir) {
    SpoolingEventSink sink =
        SpoolingEventSink.open(
            SensorIdentity.boot("test-sensor", Network.PREVIEW, "light-body", "bean-sentry/0.1"),
            SentryClock.systemDefault(),
            dir,
            1 << 20,
            1 << 20,
            1 << 20,
            1 << 20);
    PeerContext peer = PeerContext.forPeer("preview", "1.2.3.4", 3001, 2, new byte[] {9}, "k");
    sink.publish(new SentryPayload.TxIdSeen(b(1, 32), 10, "n2n", true), peer);
    sink.publish(new SentryPayload.TxIdSeen(b(2, 32), 20, "n2n", false), peer);
    sink.publishRawObject(new RawObject(RawObject.Kind.TX, b(3, 32), b(4, 80)));
    sink.flush();
    return sink;
  }

  @Test
  @Timeout(30)
  void drainsPostsAndAcksOn200(@TempDir Path dir) throws IOException {
    AtomicReference<byte[]> captured = new AtomicReference<>();
    HttpServer stub = stub(new AtomicInteger(200), captured);
    try (SpoolingEventSink sink = sinkWith3Records(dir)) {
      HttpEventUploader up =
          new HttpEventUploader(
              "http://127.0.0.1:" + stub.getAddress().getPort(),
              "",
              16L << 20,
              Duration.ofSeconds(5),
              Duration.ofSeconds(10));

      assertEquals(3, up.drainOnce(sink), "two events + one raw object shipped");
      IngestBatch batch = IngestBatchCodec.decode(captured.get());
      assertEquals("test-sensor", batch.sensorId());
      assertEquals(2, batch.eventRecords().size());
      assertEquals(1, batch.rawRecords().size());

      assertEquals(0, up.drainOnce(sink), "acked on 200 → nothing left to ship");
    } finally {
      stub.stop(0);
    }
  }

  @Test
  @Timeout(30)
  void doesNotAckWhenCollectorErrors(@TempDir Path dir) throws IOException {
    AtomicInteger status = new AtomicInteger(503);
    HttpServer stub = stub(status, new AtomicReference<>());
    try (SpoolingEventSink sink = sinkWith3Records(dir)) {
      HttpEventUploader up =
          new HttpEventUploader(
              "http://127.0.0.1:" + stub.getAddress().getPort(),
              "",
              16L << 20,
              Duration.ofSeconds(5),
              Duration.ofSeconds(10));

      assertEquals(0, up.drainOnce(sink), "a 503 ships nothing and acks nothing");
      status.set(200);
      assertEquals(3, up.drainOnce(sink), "records survived and ship once the collector recovers");
    } finally {
      stub.stop(0);
    }
  }

  private static HttpServer stub(AtomicInteger status, AtomicReference<byte[]> captured)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/ingest/batch",
        ex -> {
          captured.set(ex.getRequestBody().readAllBytes());
          byte[] body = "{}".getBytes();
          ex.sendResponseHeaders(status.get(), body.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    return server;
  }
}
