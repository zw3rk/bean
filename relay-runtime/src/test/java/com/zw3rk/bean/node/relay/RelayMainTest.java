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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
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
    assertEquals(RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES, cfg.txBufferMaxBytes());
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
              "--tx-buffer-max-bytes", "1048576",
              "--reconnect-backoff-ms", "250"
            });
    assertEquals(1L, cfg.networkMagic());
    assertEquals("bean.example", cfg.upstreamHost());
    assertEquals(4001, cfg.upstreamPort());
    assertEquals(4002, cfg.listenPort());
    assertEquals(3000, cfg.windowHeaders());
    assertEquals(500, cfg.bodyCacheBlocks());
    assertEquals(0, cfg.txBuffer(), "tx-buffer 0 ⇒ chain fan-out only");
    assertEquals(1_048_576L, cfg.txBufferMaxBytes());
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
  void txBufferMaxBytesMustBePositive() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseConfig(
                new String[] {"--upstream", "h:3001", "--tx-buffer-max-bytes", "0"}));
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

  // ---- multi-network mode: --net <network>:<key=value,...> ------------------------------------

  @Test
  void twoNetSpecsParseToTwoConfigsWithTheRightMagicsPortsVKeysAndSwarm() {
    String coldVKey = "ab".repeat(32); // 64 hex chars = 32 bytes
    List<RelayService.Config> cfgs =
        RelayMain.parseNetConfigs(
            new String[] {
              "--net",
              "preview:listen=3001,upstream-listen=4001,pool-cold-vkey=" + coldVKey + ",swarm",
              "--net",
              "preprod:listen=3002,upstream=bean.lan:3002"
            });
    assertEquals(2, cfgs.size());

    RelayService.Config preview = cfgs.get(0);
    assertEquals(2L, preview.networkMagic(), "preview magic");
    assertEquals(3001, preview.listenPort());
    assertEquals(4001, preview.upstreamListenPort());
    assertEquals(coldVKey, preview.poolColdVKeyHex());
    assertTrue(preview.swarm());
    assertEquals(432 + 600, preview.windowHeaders(), "window defaults to k(preview) + margin");

    RelayService.Config preprod = cfgs.get(1);
    assertEquals(1L, preprod.networkMagic(), "preprod magic");
    assertEquals(3002, preprod.listenPort());
    assertEquals(0, preprod.upstreamListenPort(), "preprod is dial mode");
    assertEquals("bean.lan", preprod.upstreamHost());
    assertEquals(3002, preprod.upstreamPort());
    assertFalse(preprod.swarm());
    assertEquals(2160 + 600, preprod.windowHeaders(), "window defaults to k(preprod) + margin");
  }

  @Test
  void aDuplicatePortAcrossNetsIsRejected() {
    String coldVKey = "ab".repeat(32);
    // preprod's fan-out :4001 collides with preview's upstream-listen :4001.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                RelayMain.parseNetConfigs(
                    new String[] {
                      "--net",
                      "preview:listen=3001,upstream-listen=4001,pool-cold-vkey=" + coldVKey,
                      "--net",
                      "preprod:listen=4001,upstream=bean.lan:3002"
                    }));
    assertTrue(ex.getMessage().contains("4001"), ex.getMessage());
  }

  @Test
  void netUpstreamListenWithoutAColdVKeyIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseNetConfigs(
                new String[] {"--net", "preview:listen=3001,upstream-listen=4001"}));
  }

  @Test
  void netExactlyOneUpstreamSourceIsRequired() {
    // Neither upstream nor upstream-listen.
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseNetConfigs(new String[] {"--net", "preview:listen=3001"}));
    // Both upstream and upstream-listen.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseNetConfigs(
                new String[] {
                  "--net",
                  "preview:listen=3001,upstream-listen=4001,pool-cold-vkey="
                      + "ab".repeat(32)
                      + ",upstream=bean.lan:3001"
                }));
  }

  @Test
  void netListenIsRequired() {
    assertThrows(
        IllegalArgumentException.class,
        () -> RelayMain.parseNetConfigs(new String[] {"--net", "preview:upstream=bean.lan:3001"}));
  }

  @Test
  void anUnknownNetKeyIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            RelayMain.parseNetConfigs(
                new String[] {"--net", "preview:listen=3001,upstream=bean.lan:3001,bogus=1"}));
  }

  @Test
  void netMixedWithLegacySingleNetworkFlagsIsRejected() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                RelayMain.netSpecs(
                    new String[] {
                      "--net", "preview:listen=3001,upstream=bean.lan:3001", "--network", "preview"
                    }));
    assertTrue(ex.getMessage().contains("--network"), ex.getMessage());
  }

  @Test
  void netBodyStoreDiskAndDirAndTxBufferOverrideTheirDefaults() {
    RelayService.Config cfg =
        RelayMain.parseNetSpec(
            "preview:listen=3001,upstream=bean.lan:3001,body-store=disk,body-dir=/data/b,tx-buffer=0,tx-buffer-max-bytes=1048576,window-headers=2000");
    assertEquals("disk", cfg.bodyStore());
    assertEquals("/data/b", cfg.bodyDir());
    assertEquals(0, cfg.txBuffer());
    assertEquals(1_048_576L, cfg.txBufferMaxBytes());
    assertEquals(2000, cfg.windowHeaders());
  }

  // ---- custom network magic: magic=<n> (e.g. leios / magic 164) ------------------------------

  @Test
  void netMagicKeyOverridesTheNetworkNameLookup() {
    // leios (magic 164) is not in the NetworkTarget registry; magic= lets the relay serve any
    // custom-magic network without a registry entry (mirrors the sentry's Network.of(tag, magic)).
    RelayService.Config cfg =
        RelayMain.parseNetSpec(
            "leios:listen=3003,upstream=leios-node.play.dev.cardano.org:3001,magic=164");
    assertEquals(164L, cfg.networkMagic(), "magic= drives the network magic, not the name");
    assertEquals(3003, cfg.listenPort());
    assertEquals(2160 + 600, cfg.windowHeaders(), "non-preview magic ⇒ k=2160 default window");
  }

  @Test
  void leiosProducerDialInSpecParses4003AuthFanout3003Magic164() {
    String coldVKey = "00".repeat(32);
    RelayService.Config cfg =
        RelayMain.parseNetSpec(
            "leios:listen=3003,upstream-listen=4003,pool-cold-vkey="
                + coldVKey
                + ",magic=164,swarm,body-store=disk,body-dir=/data/leios,advertise=203.0.113.10:3003");

    assertEquals(164L, cfg.networkMagic());
    assertEquals(3003, cfg.listenPort());
    assertEquals(4003, cfg.upstreamListenPort());
    assertEquals(coldVKey, cfg.poolColdVKeyHex());
    assertEquals("disk", cfg.bodyStore());
    assertEquals("/data/leios", cfg.bodyDir());
    assertEquals("203.0.113.10:3003", cfg.advertise());
    assertTrue(cfg.swarm(), "active Fly Leios relay participates in swarm/PeerSharing");
  }

  @Test
  void netExplicitMagicWinsEvenForABuiltInName() {
    // An explicit magic= overrides the name's registry magic (documents the precedence).
    RelayService.Config cfg =
        RelayMain.parseNetSpec("preview:listen=3001,upstream=bean.lan:3001,magic=42");
    assertEquals(42L, cfg.networkMagic());
  }

  @Test
  void netUnknownNetworkWithoutMagicIsRejected() {
    // Without magic=, a non-built-in name falls through to NetworkTarget.resolve, which throws
    // — so a custom network is only usable when its magic is given explicitly. ("leios" used to be
    // the example here, but it is now a built-in named net (magic 164); "devnet" is genuinely
    // unknown, matching NetworkTargetTest's unknown-net example.)
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> RelayMain.parseNetSpec("devnet:listen=3003,upstream=devnet-relay.example:3001"));
    assertTrue(ex.getMessage().contains("devnet"), ex.getMessage());
  }

  // ---- PeerSharing self-advertisement: --advertise / advertise=<host:port> -------------------

  @Test
  void netAdvertiseKeySetsThePublicAddress() {
    RelayService.Config cfg =
        RelayMain.parseNetSpec(
            "preview:listen=3001,upstream=bean.lan:3001,swarm,advertise=1.2.3.4:3001");
    assertEquals("1.2.3.4:3001", cfg.advertise(), "the fly anycast IPv4 + fan-out port");
  }

  @Test
  void singleNetworkAdvertiseFlagSetsThePublicAddress() {
    RelayService.Config cfg =
        RelayMain.parseConfig(new String[] {"--upstream", "h:3001", "--advertise", "host:3001"});
    assertEquals("host:3001", cfg.advertise());
  }

  @Test
  void advertiseDefaultsToNullWhenAbsent() {
    assertNull(
        RelayMain.parseConfig(new String[] {"--upstream", "h:3001"}).advertise(),
        "single-network: no --advertise ⇒ PeerSharing self-advertisement off");
    assertNull(
        RelayMain.parseNetSpec("preview:listen=3001,upstream=bean.lan:3001").advertise(),
        "--net: no advertise= ⇒ PeerSharing self-advertisement off");
  }

  // ---- #96 PROXY protocol: proxy-proto valueless flag / --proxy-proto ------------------------

  @Test
  void netProxyProtoTokenEnablesTheProxyHeader() {
    RelayService.Config on =
        RelayMain.parseNetSpec("preview:listen=3001,upstream=bean.lan:3001,swarm,proxy-proto");
    assertTrue(on.expectProxyHeader(), "the proxy-proto token turns on PROXY-header parsing");
    RelayService.Config off =
        RelayMain.parseNetSpec("preview:listen=3001,upstream=bean.lan:3001,swarm");
    assertFalse(off.expectProxyHeader(), "no proxy-proto token ⇒ off (the WG/direct default)");
  }

  @Test
  void singleNetworkProxyProtoFlag() {
    assertTrue(
        RelayMain.parseConfig(new String[] {"--upstream", "h:3001", "--proxy-proto"})
            .expectProxyHeader());
    assertFalse(
        RelayMain.parseConfig(new String[] {"--upstream", "h:3001"}).expectProxyHeader(),
        "no --proxy-proto ⇒ off");
  }
}
