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
