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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end LeiosAnnounce over loopback: our {@link LeiosAnnounceServer} (producer) diffuses a
 * fixed set of EB announcements and our {@link LeiosAnnounceClient} (consumer) drains them into a
 * sink across the real mux — exercising the credit grant, announcement diffusion, and Done.
 */
final class LeiosAnnounceLoopbackTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(20)
  void consumerDrainsEveryAnnouncement() throws IOException, InterruptedException {
    int n = 4;
    var announcements = new java.util.ArrayList<LeiosAnnounce.BlockAnnouncement>();
    for (int i = 0; i < n; i++) {
      byte[] ebHash = new byte[32];
      ebHash[0] = (byte) i;
      announcements.add(new LeiosAnnounce.BlockAnnouncement(100 + i, ebHash, 1000 + i));
    }
    // Source: hand out the whole batch once, then report finished.
    LeiosAnnounceServer.Source source =
        new LeiosAnnounceServer.Source() {
          private boolean drained = false;

          @Override
          public List<LeiosAnnounce.BlockAnnouncement> poll(int max) {
            if (drained) {
              return List.of();
            }
            drained = true;
            return List.copyOf(announcements);
          }

          @Override
          public boolean finished() {
            return drained;
          }
        };

    List<LeiosAnnounce.BlockAnnouncement> received = new CopyOnWriteArrayList<>();
    CountDownLatch done = new CountDownLatch(n);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread.ofVirtual()
        .start(
            new LeiosAnnounceServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_ANNOUNCE), source)
                ::run);
    Thread.ofVirtual()
        .start(
            () ->
                new LeiosAnnounceClient(clientMux.channel(MiniProtocolId.LEIOS_ANNOUNCE), 16)
                    .run(
                        a -> {
                          received.add(a);
                          done.countDown();
                        }));

    assertTrue(done.await(10, TimeUnit.SECONDS), "all " + n + " announcements drained");
    assertEquals(n, received.size());
    for (int i = 0; i < n; i++) {
      assertEquals(100 + i, received.get(i).slot());
      assertEquals(1000 + i, received.get(i).height());
      byte[] expected = new byte[32];
      expected[0] = (byte) i;
      assertArrayEquals(expected, received.get(i).ebHash());
    }
  }
}
