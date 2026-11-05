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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** {@link NetworkTarget} resolution: the named networks and the {@code host:port:magic} override. */
final class NetworkTargetTest {

  @Test
  void fromSpecParsesHostPortMagic() {
    NetworkTarget t = NetworkTarget.fromSpec("127.0.0.1:3001:42");
    assertEquals("127.0.0.1", t.host());
    assertEquals(3001, t.port());
    assertEquals(42L, t.magic());
  }

  @Test
  void namedNetworksAreUnchanged() {
    assertEquals(2L, NetworkTarget.resolve("preview").magic());
    assertEquals(1L, NetworkTarget.resolve("preprod").magic());
    assertEquals(764824073L, NetworkTarget.resolve("mainnet").magic());
  }

  @Test
  void leiosResolvesToTheMagic164Testnet() {
    // The magic-164 Leios prototype testnet is a first-class named net (restored after the B3
    // refactor dropped it, which crashed --network leios). A --target host:port:164 spec overrides
    // host/port, but the name alone must still resolve to magic 164 + the default leios relay.
    NetworkTarget leios = NetworkTarget.resolve("leios");
    assertEquals(164L, leios.magic());
    assertEquals("leios-node.play.dev.cardano.org", leios.host());
    assertEquals(3001, leios.port());
  }

  @Test
  void malformedInputsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("127.0.0.1:3001"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("host:abc:42"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.resolve("devnet"));
  }

  @Test
  void peerlessCarriesMagicWithNoUpstream() {
    NetworkTarget t = NetworkTarget.peerless(42L);
    assertEquals(42L, t.magic());
    assertEquals(true, t.isPeerless());
  }

  @Test
  void peerlessSpecFormParses() {
    NetworkTarget t = NetworkTarget.fromSpec("peerless:42");
    assertEquals(42L, t.magic());
    assertEquals(true, t.isPeerless());
  }

  @Test
  void namedAndHostTargetsAreNotPeerless() {
    assertEquals(false, NetworkTarget.resolve("mainnet").isPeerless());
    assertEquals(false, NetworkTarget.resolve("leios").isPeerless());
    assertEquals(false, NetworkTarget.fromSpec("127.0.0.1:3001:42").isPeerless());
  }

  @Test
  void malformedPeerlessSpecsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("peerless:"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("peerless:abc"));
  }

  @Test
  void resolveOrPeerlessFallsBackToGenesisMagicForCustomLabels() {
    NetworkTarget t =
        NetworkTarget.resolveOrPeerless("devnet", java.util.OptionalLong.of(42L));
    assertEquals(42L, t.magic());
    assertEquals(true, t.isPeerless());
  }

  @Test
  void resolveOrPeerlessKeepsNamedNetworksByteIdentical() {
    // A named network resolves to its relay even when a genesis magic is supplied: the fallback
    // never overrides resolve().
    NetworkTarget t =
        NetworkTarget.resolveOrPeerless("mainnet", java.util.OptionalLong.of(42L));
    assertEquals(764824073L, t.magic());
    assertEquals(false, t.isPeerless());
    assertEquals("backbone.cardano.iog.io", t.host());
  }

  @Test
  void resolveOrPeerlessRefusesUnknownLabelWithoutGenesisMagic() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NetworkTarget.resolveOrPeerless("devnet", java.util.OptionalLong.empty()));
  }

  @Test
  void resolveOrPeerlessRefusesTypoLabelOnAPublicMagic() {
    // A mistyped public label ("mainet") with the real mainnet genesis must refuse
    // fail-closed instead of silently booting a peerless node on a public magic.
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                NetworkTarget.resolveOrPeerless(
                    "mainet", java.util.OptionalLong.of(764824073L)));
    assertTrue(
        thrown.getMessage().contains("mainet"),
        "the refusal must name the offending label, got: " + thrown.getMessage());
  }
}
