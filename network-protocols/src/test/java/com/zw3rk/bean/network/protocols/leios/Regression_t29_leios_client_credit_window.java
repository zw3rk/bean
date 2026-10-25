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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.MuxChannel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T29: the Leios consumer clients fail closed on credit-window violations. A zero (or negative)
 * grant is rejected at construction, and every data message is checked against the remaining window
 * before it is consumed. The loopback below streams more announcements than one window holds,
 * pinning that the legitimate regrant boundary does not trip the guard.
 */
final class Regression_t29_leios_client_credit_window {

  @Test
  void zeroAndNegativeCreditAreRejectedAtConstruction() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotesClient(null, 0),
        "a zero vote grant must be rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVotesClient(null, -1),
        "a negative vote grant must be rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosAnnounceClient(null, 0),
        "a zero announce grant must be rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosAnnounceClient(null, -3),
        "a negative announce grant must be rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosBlockNotifyClient(null, 0),
        "a zero notify grant must be rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosBlockNotifyClient(null, -7),
        "a negative notify grant must be rejected");
  }

  @Test
  @Timeout(20)
  void streamingAcrossTheRegrantBoundaryDoesNotTripTheGuard() throws Exception {
    int n = 5;
    List<LeiosAnnounce.BlockAnnouncement> announcements = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] ebHash = new byte[32];
      ebHash[0] = (byte) i;
      announcements.add(new LeiosAnnounce.BlockAnnouncement(100 + i, ebHash, 1000 + i));
    }
    List<LeiosAnnounce.BlockAnnouncement> received = new CopyOnWriteArrayList<>();
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel producer = muxes.server.responderChannel(MiniProtocolId.LEIOS_ANNOUNCE);
      Thread producerThread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    // Rogue shape, honest volume: more than one window (credit 2) before Done.
                    // The client regrants at each boundary and must drain all five.
                    for (LeiosAnnounce.BlockAnnouncement a : announcements) {
                      producer.send(a.encode());
                    }
                    producer.send(new LeiosAnnounce.Done().encode());
                  });
      new LeiosAnnounceClient(muxes.client.channel(MiniProtocolId.LEIOS_ANNOUNCE), 2)
          .run(received::add);
      producerThread.join(TimeUnit.SECONDS.toMillis(10));
      assertEquals(n, received.size(), "all five announcements drain across two regrants");
      for (int i = 0; i < n; i++) {
        assertEquals(100 + i, received.get(i).slot());
      }
    }
    // A ProtocolException on the legitimate regrant path would propagate out of run() and fail
    // this test, so reaching here pins the guard to genuine over-window pushes only.
  }
}
