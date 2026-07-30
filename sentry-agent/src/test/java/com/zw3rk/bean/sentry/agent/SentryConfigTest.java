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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.protocol.CapturePolicy;
import com.zw3rk.bean.sentry.protocol.Network;
import java.util.Properties;
import org.junit.jupiter.api.Test;

final class SentryConfigTest {

  @Test
  void parsesPeersAndAppliesDefaults() {
    Properties p = new Properties();
    p.setProperty("peers", "relay-a.example:3001, 203.0.113.7:4001");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertEquals(2, c.peers().size());
    assertEquals("relay-a.example", c.peers().get(0).host());
    assertEquals(3001, c.peers().get(0).port());
    assertEquals(4001, c.peers().get(1).port());
    assertEquals(Network.PREVIEW, c.network()); // default
    assertEquals("sentry-local", c.sensorId()); // default
    assertEquals("light-body", c.profile()); // default
  }

  @Test
  void singleNetworkConfigYieldsOnePrimaryUnit() {
    Properties p = new Properties();
    p.setProperty("network", "preprod");
    p.setProperty("peers", "relay:3001");
    p.setProperty("target.peers", "4");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertEquals(1, c.networks().size());
    assertEquals(Network.PREPROD, c.networks().get(0).network());
    assertEquals(Network.PREPROD, c.network(), "primary mirrors the single unit");
    assertEquals(4, c.networks().get(0).targetPeers());
    assertEquals(4, c.targetPeers());
    assertEquals(60_000, c.readTimeoutMillis()); // sentry default (shorter than the mux's 135 s)
    assertEquals(131_072, c.seenTxMax(), "lean default — the fleet bloom does the real dedup");
    assertEquals(4_096, c.seenBlockMax());
  }

  @Test
  void seenCacheSizesAreConfigurable() {
    Properties p = new Properties();
    p.setProperty("seen.tx.max", "50000");
    p.setProperty("seen.block.max", "1024");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertEquals(50_000, c.seenTxMax());
    assertEquals(1_024, c.seenBlockMax());
  }

  @Test
  void inboundPortsAndAdvertiseAddressesParse() {
    Properties p = new Properties();
    p.setProperty("networks", "preview,mainnet");
    p.setProperty("preview.peers", "r:3001");
    p.setProperty("preview.inbound.port", "3001");
    p.setProperty("mainnet.peers", "m:3001"); // mainnet.inbound.port unset ⇒ 0 (no inbound)
    p.setProperty("advertise.v4", "137.66.56.242");
    p.setProperty("advertise.v6", "2a09:8280:1::12f:d029:0");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertEquals(3001, c.networks().get(0).inboundPort(), "preview inbound port");
    assertEquals(0, c.networks().get(1).inboundPort(), "unset ⇒ no inbound listener");
    assertEquals("137.66.56.242", c.advertiseV4());
    assertEquals("2a09:8280:1::12f:d029:0", c.advertiseV6());
  }

  @Test
  void retiredOutboundPeerselectionFlagIsAcceptedAsANoOp() {
    Properties p = new Properties();
    p.setProperty("peers", "r:3001");
    assertTrue(
        SentryConfig.fromProperties(p).outboundPeerselection(),
        "provider-backed outbound is unconditional");
    p.setProperty("outbound.peerselection", "false");
    assertTrue(
        SentryConfig.fromProperties(p).outboundPeerselection(),
        "the retired false spelling remains parse-compatible but cannot revive legacy code");
    p.setProperty("outbound.peerselection", "true");
    assertTrue(SentryConfig.fromProperties(p).outboundPeerselection());
  }

  @Test
  void inboundIsDisabledByDefault() {
    Properties p = new Properties();
    p.setProperty("peers", "r:3001");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertEquals(0, c.networks().get(0).inboundPort(), "no inbound.port ⇒ outbound-only");
    assertEquals("", c.advertiseV4());
    assertEquals("", c.advertiseV6());
  }

  @Test
  void multiNetworkConfigYieldsAUnitPerNetwork() {
    Properties p = new Properties();
    p.setProperty("networks", "preview, preprod, mainnet");
    p.setProperty("preview.peers", "preview-relay:3001");
    p.setProperty("preview.target.peers", "3");
    p.setProperty("preprod.peers", "preprod-relay:3001");
    p.setProperty("mainnet.peers", "mainnet-a:3001,mainnet-b:3001");
    p.setProperty("target.peers", "8"); // the per-net fallback
    SentryConfig c = SentryConfig.fromProperties(p);

    assertEquals(3, c.networks().size());
    assertEquals(Network.PREVIEW, c.networks().get(0).network());
    assertEquals(3, c.networks().get(0).targetPeers(), "per-net target override");
    assertEquals(Network.PREPROD, c.networks().get(1).network());
    assertEquals(8, c.networks().get(1).targetPeers(), "falls back to the global target.peers");
    assertEquals(Network.MAINNET, c.networks().get(2).network());
    assertEquals(2, c.networks().get(2).peers().size());
    assertEquals(Network.PREVIEW, c.network(), "primary mirrors the first unit");
    assertEquals("preview-relay", c.peers().get(0).host());
  }

  @Test
  void profileSelectsCaptureConfig() {
    Properties p = new Properties();
    p.setProperty("profile", "light-id");
    assertEquals(
        CapturePolicy.Mode.IDS_ONLY,
        SentryConfig.fromProperties(p).captureConfig().capturePolicy().mode());

    p.setProperty("profile", "light-body");
    assertEquals(
        CapturePolicy.Mode.BODIES_NEW_LOCAL,
        SentryConfig.fromProperties(p).captureConfig().capturePolicy().mode());
  }

  @Test
  void computeTxIdFlowsIntoCaptureConfig() {
    Properties p = new Properties();
    p.setProperty("compute.txid", "true");
    assertTrue(SentryConfig.fromProperties(p).captureConfig().computeTxId());
  }

  @Test
  void networkParsedCaseInsensitively() {
    Properties p = new Properties();
    p.setProperty("network", "MAINNET");
    assertEquals(Network.MAINNET, SentryConfig.fromProperties(p).network());
    assertEquals(764824073L, SentryConfig.fromProperties(p).network().magic());
  }

  @Test
  void customNetworkTagWithExplicitMagic() {
    Properties p = new Properties();
    p.setProperty("network", "leios");
    p.setProperty("network.magic", "164");
    Network n = SentryConfig.fromProperties(p).network();
    assertEquals("leios", n.tag());
    assertEquals(164L, n.magic());
  }

  @Test
  void unknownNetworkWithoutMagicIsRejected() {
    Properties p = new Properties();
    p.setProperty("network", "some-devnet");
    assertThrows(IllegalArgumentException.class, () -> SentryConfig.fromProperties(p));
  }

  @Test
  void peerSharingAndTargetDefaultsAndOverrides() {
    SentryConfig d = SentryConfig.fromProperties(new Properties());
    assertTrue(d.peerSharing(), "P2P peer discovery on by default");
    assertEquals(10, d.targetPeers());
    assertTrue(d.captureConfig().peerSharing());

    Properties p = new Properties();
    p.setProperty("peer.sharing", "false");
    p.setProperty("target.peers", "25");
    p.setProperty("peer.share.amount", "20");
    SentryConfig c = SentryConfig.fromProperties(p);
    assertFalse(c.peerSharing());
    assertEquals(25, c.targetPeers());
    assertEquals(20, c.captureConfig().peerShareAmount());
  }
}
