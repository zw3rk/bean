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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.protocol.Network;
import com.zw3rk.bean.sentry.protocol.PeerContext;
import com.zw3rk.bean.sentry.protocol.SensorIdentity;
import com.zw3rk.bean.sentry.protocol.SentryClock;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LocalDirUploaderTest {

  private static byte[] b(int v, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) v);
    return out;
  }

  private SpoolingEventSink openSink(Path dir) {
    return SpoolingEventSink.open(
        SensorIdentity.boot("s", Network.PREVIEW, "light-body", "t"),
        SentryClock.systemDefault(),
        dir,
        1 << 20,
        1 << 20,
        1 << 20,
        1 << 20);
  }

  @Test
  void drainsEventsToJsonlAndRawToFilesThenAcks(@TempDir Path dir) throws IOException {
    Path spool = dir.resolve("spool");
    Path out = dir.resolve("out");
    PeerContext peer = PeerContext.forPeer("preview", "1.2.3.4", 3001, 2, new byte[] {1}, "k");

    try (SpoolingEventSink sink = openSink(spool)) {
      sink.publish(new SentryPayload.TxIdSeen(b(0xAA, 32), 100, "n2n_tx_submission", true), peer);
      sink.publish(
          new SentryPayload.BlockHeaderSeen(b(1, 32), b(2, 32), 42, 7, b(3, 32), b(4, 28), 1234L, 0, 0), peer);
      RawObject raw = new RawObject(RawObject.Kind.TX, b(0x55, 32), b(0x66, 80));
      sink.publishRawObject(raw);
      sink.flush();

      LocalDirUploader uploader = new LocalDirUploader(out);
      int shipped = uploader.drainOnce(sink);
      assertEquals(3, shipped, "two events + one raw object");

      List<String> lines = Files.readAllLines(out.resolve("events.jsonl"));
      assertEquals(2, lines.size());
      assertTrue(lines.get(0).contains("\"event_kind\":\"tx_id_seen\""), lines.get(0));
      assertTrue(lines.get(1).contains("\"event_kind\":\"block_header_seen\""), lines.get(1));

      Path rawFile = out.resolve("raw").resolve(raw.key());
      assertTrue(Files.exists(rawFile), "raw object stored by content key " + raw.key());
      assertEquals(80, Files.size(rawFile));

      // Everything was acknowledged: a second drain ships nothing.
      assertEquals(0, uploader.drainOnce(sink));
    }
  }
}
