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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.util.Collections;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * L3: the listener's bind address. The default is the wildcard, as before; the setting is
 * honoured.
 */
final class InboundN2nListenerBindAddressTest {

  private static InboundN2nListener.Settings base() {
    return new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, 32);
  }

  private static InboundN2nListener.ChainView emptyChain() {
    return InboundN2nListenerLeiosLayerTestChain.empty();
  }

  /** A non-loopback IPv4 address of this host, or empty when it has none. */
  private static Optional<InetAddress> nonLoopbackIpv4() throws SocketException {
    for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      if (!nic.isUp() || nic.isLoopback() || nic.isPointToPoint() || nic.isVirtual()) {
        continue;
      }
      for (InetAddress a : Collections.list(nic.getInetAddresses())) {
        if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
          return Optional.of(a);
        }
      }
    }
    return Optional.empty();
  }

  private static boolean connects(InetAddress to, int port) {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(to, port), 2_000);
      return true;
    } catch (java.io.IOException refused) {
      return false;
    }
  }

  @Test
  void theDefaultSettingsCarryNoBindAddress() {
    assertTrue(base().bindAddress().isEmpty(), "no bind address: the wildcard, as before");
    assertEquals(
        Optional.of(InetAddress.getLoopbackAddress()),
        base().withBindAddress(InetAddress.getLoopbackAddress()).bindAddress());
    assertTrue(base().withBindAddress(null).bindAddress().isEmpty());
  }

  @Test
  @Timeout(20)
  void theDefaultBindsEveryInterfaceAndTheSettingHonoursLoopbackOnly() throws Exception {
    InetAddress lan = nonLoopbackIpv4().orElse(null);
    assumeTrue(lan != null, "no non-loopback IPv4 address on this host");

    // Default: the wildcard bind is reachable through the host's own non-loopback address.
    try (N2nResponderSession open = InboundN2nListener.open(base(), emptyChain())) {
      open.start();
      assertTrue(connects(lan, open.port()), "the default listens on every interface");
    }

    // Loopback bind: reachable on loopback, refused on the non-loopback address.
    try (N2nResponderSession loop =
        InboundN2nListener.open(
            base().withBindAddress(InetAddress.getLoopbackAddress()), emptyChain())) {
      loop.start();
      assertTrue(connects(InetAddress.getLoopbackAddress(), loop.port()));
      assertTrue(!connects(lan, loop.port()), "a loopback bind is not reachable on " + lan);
    }
  }
}
