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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

final class PeerSelectionRuntimeTest {

  private static final PeerDeliveryObserver.Peer PEER =
      new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, 3001);

  @Test
  void deterministicTransportLifecycleStaysBehindFacadeTypes() {
    AtomicBoolean activated = new AtomicBoolean();
    AtomicBoolean closed = new AtomicBoolean();
    PeerSelectionRuntime.Transport transport =
        peer ->
            Optional.of(
                new PeerSelectionRuntime.Connection() {
                  @Override
                  public PeerDeliveryObserver.Peer peer() {
                    return peer;
                  }

                  @Override
                  public void activate() {
                    activated.set(true);
                  }

                  @Override
                  public void deactivate() {
                    activated.set(false);
                  }

                  @Override
                  public List<PeerDeliveryObserver.Peer> discover(int limit) {
                    return List.of();
                  }

                  @Override
                  public boolean isAlive() {
                    return !closed.get();
                  }

                  @Override
                  public boolean supportsPeerSharing() {
                    return false;
                  }

                  @Override
                  public void close() {
                    closed.set(true);
                  }
                });
    PeerSelectionRuntime.Settings settings =
        new PeerSelectionRuntime.Settings(
            new PeerSelectionRuntime.Targets(0, 1, 1, 1),
            Set.of(),
            Set.of(PEER),
            Duration.ofMillis(1));

    try (PeerSelectionRuntime runtime =
        PeerSelectionRuntime.createDeterministic(
            settings, transport, new PeerDeliveryObserver(), Runnable::run)) {
      runtime.converge(8);
      assertTrue(activated.get());
      assertEquals(Set.of(PEER), runtime.snapshot().active());
    }
    assertTrue(closed.get());
  }

  @Test
  void targetAndSnapshotInvariantsAreFailClosedAndImmutable() {
    assertThrows(
        IllegalArgumentException.class, () -> new PeerSelectionRuntime.Targets(0, 1, 0, 1));
    PeerSelectionRuntime.Snapshot snapshot =
        new PeerSelectionRuntime.Snapshot(Set.of(PEER), Set.of(PEER), Set.of(), false);
    assertFalse(snapshot.running());
    assertThrows(UnsupportedOperationException.class, () -> snapshot.known().clear());
  }

  @Test
  void publicSurfaceDoesNotExposeNetworkImplementationObjects() {
    Set<String> forbidden =
        Set.of("Mux", "MuxChannel", "Bearer", "Socket", "Thread", "PeerSelectionLoop");
    for (var method : PeerSelectionRuntime.class.getMethods()) {
      String signature = method.toGenericString();
      assertTrue(
          forbidden.stream().noneMatch(signature::contains),
          () -> "implementation object leaked by " + signature);
    }
  }
}
