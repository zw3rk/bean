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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/**
 * N2N-7: the handshake initiator must reject a peer that "accepts" a version it never proposed (a
 * downgrade) or echoes a different network magic (wrong network), rather than silently proceeding.
 */
final class HandshakeClientTest {

  private static final long MAGIC = 2; // Preview

  @Test
  void acceptsAValidlyNegotiatedVersionAndMagic() {
    HandshakeResult accepted =
        new HandshakeResult.Accepted(13, new VersionData(MAGIC, true, 0, false));
    assertSame(accepted, HandshakeClient.validateAccepted(accepted, MAGIC, 7, 14));
  }

  @Test
  void rejectsAVersionOutsideTheProposedRange() {
    // We proposed [7..14]; the peer "accepts" 99 — a protocol violation / downgrade lever.
    HandshakeResult accepted =
        new HandshakeResult.Accepted(99, new VersionData(MAGIC, true, 0, false));
    HandshakeResult result = HandshakeClient.validateAccepted(accepted, MAGIC, 7, 14);
    HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, result);
    assertEquals(true, refused.reason().contains("outside the proposed range"), refused.reason());
  }

  @Test
  void rejectsAMismatchedNetworkMagic() {
    // The peer accepts a proposed version but echoes mainnet magic — a wrong-network peer.
    HandshakeResult accepted =
        new HandshakeResult.Accepted(13, new VersionData(764824073L, true, 0, false));
    HandshakeResult result = HandshakeClient.validateAccepted(accepted, MAGIC, 7, 14);
    HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, result);
    assertEquals(true, refused.reason().contains("network magic"), refused.reason());
  }

  @Test
  void passesARefusalThrough() {
    HandshakeResult refused = new HandshakeResult.Refused("version mismatch");
    assertSame(refused, HandshakeClient.validateAccepted(refused, MAGIC, 7, 14));
  }
}
