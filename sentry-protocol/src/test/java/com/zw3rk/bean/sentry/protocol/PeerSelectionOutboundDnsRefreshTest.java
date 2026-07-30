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

import com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** SENTRY-7: configured DNS seed names remain refreshable after provider cutover. */
final class PeerSelectionOutboundDnsRefreshTest {

  @Test
  @Timeout(20)
  void refreshReplacesRotatedRootsAndRetainsLastGoodAddressesAcrossResolutionFailure()
      throws Exception {
    AtomicReference<List<String>> addresses =
        new AtomicReference<>(List.of("192.0.2.1", "192.0.2.2"));
    PeerSelectionOutbound.HostResolver resolver =
        host -> {
          List<String> current = addresses.get();
          if (current.isEmpty()) {
            throw new UnknownHostException(host);
          }
          InetAddress[] resolved = new InetAddress[current.size()];
          for (int i = 0; i < current.size(); i++) {
            resolved[i] = InetAddress.getByName(current.get(i));
          }
          return resolved;
        };

    try (PeerSelectionOutbound outbound =
        outbound(new PeerAddress("backbone.example", 3001), resolver)) {
      outbound.start();
      awaitTrue(
          Duration.ofSeconds(3),
          () ->
              outbound
                  .configuredRoots()
                  .equals(Set.of(peer("192.0.2.1", 3001), peer("192.0.2.2", 3001))));

      addresses.set(List.of("198.51.100.9"));
      outbound.refreshRoots();
      awaitTrue(
          Duration.ofSeconds(3),
          () -> outbound.configuredRoots().equals(Set.of(peer("198.51.100.9", 3001))));

      addresses.set(List.of()); // transient NXDOMAIN/lookup failure
      outbound.refreshRoots();
      Thread.sleep(100);
      assertEquals(
          Set.of(peer("198.51.100.9", 3001)),
          outbound.configuredRoots(),
          "a failed refresh must retain the seed's last known-good roots");

      addresses.set(List.of("203.0.113.7"));
      outbound.refreshRoots();
      awaitTrue(
          Duration.ofSeconds(3),
          () -> outbound.configuredRoots().equals(Set.of(peer("203.0.113.7", 3001))));
    }
  }

  @Test
  @Timeout(20)
  void initiallyUnresolvedConfiguredNameIsRetriedWithoutRestart() throws Exception {
    AtomicReference<List<String>> addresses = new AtomicReference<>(List.of());
    PeerSelectionOutbound.HostResolver resolver =
        host -> {
          if (addresses.get().isEmpty()) {
            throw new UnknownHostException(host);
          }
          return new InetAddress[] {InetAddress.getByName(addresses.get().getFirst())};
        };

    try (PeerSelectionOutbound outbound =
        outbound(new PeerAddress("late.example", 3001), resolver)) {
      outbound.start();
      assertEquals(Set.of(), outbound.configuredRoots());

      addresses.set(List.of("203.0.113.11"));
      outbound.refreshRoots();
      awaitTrue(
          Duration.ofSeconds(3),
          () -> outbound.configuredRoots().equals(Set.of(peer("203.0.113.11", 3001))));
    }
  }

  private static PeerSelectionOutbound outbound(
      PeerAddress seed, PeerSelectionOutbound.HostResolver resolver) {
    return new PeerSelectionOutbound(
        Network.PREVIEW,
        List.of(seed),
        /* targetPeers= */ 1,
        10,
        60_000,
        /* peerSharing= */ false,
        new byte[] {1, 2, 3},
        "k",
        new CollectingSentryEventSink(),
        CaptureState.create(100, 100),
        CaptureConfig.lightBody(),
        /* knownSet= */ null,
        /* bodyCoordinator= */ null,
        List.of(),
        GeoResolver.NONE,
        "",
        resolver,
        Duration.ofDays(1));
  }

  private static PeerDeliveryObserver.Peer peer(String address, int port) {
    try {
      return PeerDeliveryObserver.Peer.of(InetAddress.getByName(address), port);
    } catch (UnknownHostException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static void awaitTrue(Duration timeout, BooleanSupplier condition)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(true, condition.getAsBoolean());
  }
}
