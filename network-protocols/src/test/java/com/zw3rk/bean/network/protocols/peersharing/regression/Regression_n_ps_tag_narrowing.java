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
package com.zw3rk.bean.network.protocols.peersharing.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Follow-up to N-KA (same class): {@link PeerSharing#decodeRequest} and {@link
 * PeerSharing#decodePeerAddress} narrowed the message tag and the address discriminator with {@code
 * (int)}, so 2^32 read as 0 and 2^32 + 1 / + 2 as 1 / 2. ouroboros-network's PeerSharing codecs
 * read both with {@code decodeWord} and match the whole value; anything else fails the decode.
 */
final class Regression_n_ps_tag_narrowing {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex.replace(" ", ""))));
  }

  /** (−) Request tag 2^32 must not narrow to MsgShareRequest (0). */
  @Test
  void aRequestTagThatNarrowsToShareRequestIsRejected() {
    assertThrows(
        ProtocolException.class,
        () -> PeerSharing.decodeRequest(reader("82 1b 0000000100000000 05")));
  }

  /** (−) Request tag 2^32 + 2 must not narrow to MsgDone (2). */
  @Test
  void aRequestTagThatNarrowsToDoneIsRejected() {
    assertThrows(
        ProtocolException.class, () -> PeerSharing.decodeRequest(reader("81 1b 0000000100000002")));
  }

  /** (−) An amount of 2^64 - 1 reads as a negative long; it must not pass the word8 check. */
  @Test
  void anAmountAboveLongRangeIsRejected() {
    assertThrows(
        ProtocolException.class,
        () -> PeerSharing.decodeRequest(reader("82 00 1b ffffffffffffffff")));
  }

  /** (−) Address discriminator 2^32 must not narrow to the IPv4 arm (0). */
  @Test
  void aDiscriminatorThatNarrowsToIpv4IsRejected() {
    assertThrows(
        ProtocolException.class,
        () -> PeerSharing.decodePeerAddress(reader("83 1b 0000000100000000 1a 04030201 19 0bb9")));
  }

  /** (−) Address discriminator 2^32 + 1 must not narrow to the IPv6 arm (1). */
  @Test
  void aDiscriminatorThatNarrowsToIpv6IsRejected() {
    assertThrows(
        ProtocolException.class,
        () ->
            PeerSharing.decodePeerAddress(
                reader("86 1b 0000000100000001 01 02 03 04 19 0bb9")));
  }

  /** (+) The genuine tags and discriminators still decode. */
  @Test
  void genuineTagsDecode() {
    assertEquals(
        new PeerSharing.Request.ShareRequest(5), PeerSharing.decodeRequest(reader("82 00 05")));
    assertInstanceOf(PeerSharing.Request.Done.class, PeerSharing.decodeRequest(reader("81 02")));
    assertInstanceOf(
        PeerAddress.Ipv4.class, PeerSharing.decodePeerAddress(reader("83 00 1a 04030201 19 0bb9")));
    assertInstanceOf(
        PeerAddress.Ipv6.class, PeerSharing.decodePeerAddress(reader("86 01 01 02 03 04 19 0bb9")));
  }
}
