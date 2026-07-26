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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Value and validation contract for a neutral N2N endpoint. */
final class PeerEndpointTest {

  @Test
  void recordEqualityAndAuthorityAreStable() {
    assertEquals(new PeerEndpoint("relay.example", 3001), new PeerEndpoint("relay.example", 3001));
    assertEquals("relay.example:3001", new PeerEndpoint("relay.example", 3001).toString());
    assertEquals("[2001:db8::1]:3001", new PeerEndpoint("2001:db8::1", 3001).toString());
  }

  @Test
  void parsesHostAndBracketedIpv6Authorities() {
    assertEquals(new PeerEndpoint("relay.example", 3001), PeerEndpoint.parse("relay.example:3001"));
    assertEquals(new PeerEndpoint("2001:db8::1", 3001), PeerEndpoint.parse("[2001:db8::1]:3001"));
  }

  @Test
  void rejectsBlankHostInvalidPortAndMalformedAuthority() {
    assertThrows(IllegalArgumentException.class, () -> new PeerEndpoint(" ", 3001));
    assertThrows(IllegalArgumentException.class, () -> new PeerEndpoint("relay.example", 0));
    assertThrows(IllegalArgumentException.class, () -> new PeerEndpoint("relay.example", 65_536));
    assertThrows(IllegalArgumentException.class, () -> PeerEndpoint.parse("relay.example"));
    assertThrows(IllegalArgumentException.class, () -> PeerEndpoint.parse("2001:db8::1:3001"));
  }
}
