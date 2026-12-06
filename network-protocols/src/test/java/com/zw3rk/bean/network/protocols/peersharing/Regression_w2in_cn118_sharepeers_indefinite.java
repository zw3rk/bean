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
package com.zw3rk.bean.network.protocols.peersharing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CN118: a non-empty MsgSharePeers list is indefinite (9f..ff); empty stays 0x80. */
final class Regression_w2in_cn118_sharepeers_indefinite {

  @Test
  void nonEmptyListIsIndefiniteAndRoundTrips() throws Exception {
    // (+) and CN118 regression
    PeerAddress a = PeerAddress.of(InetAddress.getByAddress(new byte[] {10, 0, 0, 1}), 3001);
    byte[] wire = PeerSharing.sharePeers(List.of(a));
    assertEquals((byte) 0x82, wire[0]);
    assertEquals(0x01, wire[1]);
    assertEquals((byte) 0x9f, wire[2]);
    assertEquals((byte) 0xff, wire[wire.length - 1]);
    assertEquals(
        List.of(a), PeerSharing.decodeSharePeers(new CborReader(MemorySegment.ofArray(wire))));
  }

  @Test
  void emptyListIsDefiniteZero() {
    // (-)
    byte[] wire = PeerSharing.sharePeers(List.of());
    assertEquals((byte) 0x80, wire[2]);
    assertEquals(3, wire.length);
  }
}
