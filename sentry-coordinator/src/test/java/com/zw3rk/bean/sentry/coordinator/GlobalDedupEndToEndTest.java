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
package com.zw3rk.bean.sentry.coordinator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.protocol.BodyCaptureCoordinator;
import com.zw3rk.bean.sentry.protocol.HttpCoordinatorClient;
import com.zw3rk.bean.sentry.protocol.KnownSet;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole §1 stack with NO stubs: the real edge client + body coordinator (sentry-protocol) →
 * HTTP → the real coordinator server + local body store (this module). Proves the headline property
 * end-to-end — each unique body is uploaded once fleet-wide, and once it's stored the published
 * bloom carries it so a third sentry skips without even a claim.
 */
@Timeout(30)
final class GlobalDedupEndToEndTest {

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  @Test
  void uniqueBodyUploadedOnceAcrossTwoRealSentries(@TempDir Path dir) {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "tok", "", 1 << 16, 7, 60_000, 90, 16L << 20);

    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      String url = "http://127.0.0.1:" + server.port();
      HttpCoordinatorClient client = new HttpCoordinatorClient(url, "tok");
      byte[] body = {1, 2, 3, 4, 5};

      // Sentry A fetched the body (its bloom missed) and submits it → claim + real R2 PUT.
      try (BodyCaptureCoordinator a = new BodyCaptureCoordinator(client, 256, 64)) {
        a.submit("preview", RawObject.Kind.TX, id(0xAA), body);
        a.drainBatch();
        assertEquals(1, a.uploadedCount(), "first sentry uploads the body");
      }
      assertTrue(store.has("raw/preview/tx/" + "aa".repeat(32)), "stored once");

      // Sentry B independently fetched the SAME body → the coordinator says SKIP, no second upload.
      try (BodyCaptureCoordinator b = new BodyCaptureCoordinator(client, 256, 64)) {
        b.submit("preview", RawObject.Kind.TX, id(0xAA), body);
        b.drainBatch();
        assertEquals(0, b.uploadedCount(), "second sentry uploads nothing");
        assertEquals(1, b.skippedCount());
      }

      // Once the bloom is rebuilt + pulled, a third sentry's KnownSet skips the FETCH (no claim).
      blooms.rebuild();
      KnownSet known = new KnownSet();
      client.fetchBloom("preview", 0).ifPresent(bloom -> known.update("preview", bloom));
      assertTrue(known.mightContain("preview", id(0xAA)), "the fleet bloom now carries the body");
    }
  }
}
