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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link RelayMain}'s CLI parsing + magic/k derivation (no process started). */
final class RelayMainTest {

  @Test
  void defaultsDeriveMagicKAndAFullWindowBodyCache() {
    // Preview: magic 2, k 432 ⇒ window k + 600 = 1032; body cache defaults to the full window.
    RelayService.Config cfg = RelayMain.parseConfig(new String[] {"--upstream", "10.2.0.4:3001"});
    assertEquals(2L, cfg.networkMagic());
    assertEquals("10.2.0.4", cfg.upstreamHost());
    assertEquals(3001, cfg.upstreamPort());
    assertEquals(3001, cfg.listenPort());
    assertEquals(1032, cfg.windowHeaders());
    assertEquals(1032, cfg.bodyCacheBlocks(), "body cache defaults to the full window");
    assertEquals(1024, cfg.txBuffer());
    assertEquals(5_000L, cfg.reconnectBackoffMillis());
  }

  @Test
  void preprodAndMainnetUseK2160() {
    assertEquals(
        2160 + 600,
        RelayMain.parseConfig(new String[] {"--network", "preprod", "--upstream", "h:3002"})
            .windowHeaders());
    assertEquals(
        764824073L,
        RelayMain.parseConfig(new String[] {"--network", "mainnet", "--upstream", "h:3001"})
            .networkMagic());
  }

  @Test
  void everyFlagOverridesItsDefault() {
    RelayService.Config cfg =
        RelayMain.parseConfig(
            new String[] {
              "--network", "preprod",
              "--upstream", "bean.example:4001",
              "--listen", "4002",
              "--window-headers", "3000",
              "--body-cache-blocks", "500",
              "--tx-buffer", "0",
              "--reconnect-backoff-ms", "250"
            });
    assertEquals(1L, cfg.networkMagic());
    assertEquals("bean.example", cfg.upstreamHost());
    assertEquals(4001, cfg.upstreamPort());
    assertEquals(4002, cfg.listenPort());
    assertEquals(3000, cfg.windowHeaders());
    assertEquals(500, cfg.bodyCacheBlocks());
    assertEquals(0, cfg.txBuffer(), "tx-buffer 0 ⇒ chain fan-out only");
    assertEquals(250L, cfg.reconnectBackoffMillis());
  }

  @Test
  void ipv6UpstreamIsParsedCorrectly() {
    // Bracketed IPv6 with a port.
    RelayService.Config bracketed =
        RelayMain.parseConfig(new String[] {"--upstream", "[fd00::1]:4001"});
    assertEquals("fd00::1", bracketed.upstreamHost());
    assertEquals(4001, bracketed.upstreamPort());

    // Bare IPv6 (multiple colons, no brackets) → default N2N port, NOT mis-split on the last colon.
    RelayService.Config bare = RelayMain.parseConfig(new String[] {"--upstream", "fd00::1"});
    assertEquals("fd00::1", bare.upstreamHost());
    assertEquals(3001, bare.upstreamPort());

    // Bracketed IPv6 without a port.
    RelayService.Config noPort = RelayMain.parseConfig(new String[] {"--upstream", "[::1]"});
    assertEquals("::1", noPort.upstreamHost());
    assertEquals(3001, noPort.upstreamPort());

    // A bare host (no colon) → default port.
    RelayService.Config host = RelayMain.parseConfig(new String[] {"--upstream", "bean.lan"});
    assertEquals("bean.lan", host.upstreamHost());
    assertEquals(3001, host.upstreamPort());
  }

  @Test
  void bodyStoreDefaultsToMemAndDiskTakesADir() {
    RelayService.Config mem = RelayMain.parseConfig(new String[] {"--upstream", "h:3001"});
    assertEquals("mem", mem.bodyStore(), "RAM-backed, disk-free by default");

    RelayService.Config disk =
        RelayMain.parseConfig(
            new String[] {"--upstream", "h:3001", "--body-store", "disk", "--body-dir", "/data/b"});
    assertEquals("disk", disk.bodyStore());
    assertEquals("/data/b", disk.bodyDir());

    // --body-store disk with no --body-dir gets a sensible default.
    RelayService.Config diskDefault =
        RelayMain.parseConfig(new String[] {"--upstream", "h:3001", "--body-store", "disk"});
    assertEquals("db/relay-bodies", diskDefault.bodyDir());
  }

  @Test
  void anInvalidBodyStoreIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseConfig(new String[] {"--upstream", "h:3001", "--body-store", "ssd"}));
  }

  @Test
  void upstreamIsRequired() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> RelayMain.parseConfig(new String[] {"--network", "preview"}));
    assertEquals(true, ex.getMessage().contains("--upstream"));
  }

  @Test
  void anUnknownArgumentIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseConfig(new String[] {"--upstream", "h:3001", "--bogus"}));
  }

  @Test
  void anUnknownNetworkIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseConfig(new String[] {"--network", "staging", "--upstream", "h:3001"}));
  }

  // ---- topology (i): --upstream-listen (the producer dials in) -------------------------------

  @Test
  void listenModeParsesThePortAndColdVKey() {
    String coldVKey = "ab".repeat(32); // 64 hex chars = 32 bytes
    RelayService.Config cfg =
        RelayMain.parseConfig(
            new String[] {"--upstream-listen", "4000", "--pool-cold-vkey", coldVKey});
    assertEquals(4000, cfg.upstreamListenPort());
    assertEquals(coldVKey, cfg.poolColdVKeyHex());
    assertEquals(2L, cfg.networkMagic());
  }

  @Test
  void listenModeRequiresAColdVKey() {
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseConfig(new String[] {"--upstream-listen", "4000"}));
  }

  @Test
  void listenModeRejectsAShortOrMalformedColdVKey() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseConfig(
                new String[] {"--upstream-listen", "4000", "--pool-cold-vkey", "deadbeef"}));
  }

  @Test
  void dialAndListenModesAreMutuallyExclusive() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseConfig(
                new String[] {
                  "--upstream",
                  "h:3001",
                  "--upstream-listen",
                  "4000",
                  "--pool-cold-vkey",
                  "ab".repeat(32)
                }));
  }
}
