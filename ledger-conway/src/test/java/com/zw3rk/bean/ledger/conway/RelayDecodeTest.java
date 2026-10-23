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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decodes the {@code relays : [* relay]} field of a pool-registration cert, verified against the
 * conway.cddl relay grammar: IPv4/IPv6 single_host_addr, single_host_name, multi_host_name, the
 * nil-port drop, and — crucially for the consensus decoder — byte-exact CBOR consumption.
 */
final class RelayDecodeTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static CborReader reader(String hexStr) {
    return new CborReader(MemorySegment.ofArray(hex(hexStr)));
  }

  @Test
  void decodesEachRelayKindAndNormalises() {
    // A relays array of 5 entries:
    //  1) single_host_addr ipv4 1.2.3.4 : 3001  ->  84 00 19 0bb9 44 01020304 f6
    //  2) single_host_name "a.b" : 30           ->  83 01 18 1e   63 612e62
    //  3) multi_host_name "x.io"                ->  82 02         64 782e696f
    //  4) single_host_addr ipv6 ::..0f : 7      ->  84 00 07 f6   50 000102...0f
    //  5) single_host_addr nil-port (dropped)   ->  84 00 f6 44 05060708 f6
    String relays =
        "85"
            + "84 00 19 0bb9 44 01020304 f6"
            + "83 01 18 1e 63 612e62"
            + "82 02 64 782e696f"
            + "84 00 07 f6 50 000102030405060708090a0b0c0d0e0f"
            + "84 00 f6 44 05060708 f6";
    List<Relay> out = Relay.decodeList(reader(relays));

    assertEquals(4, out.size(), "the nil-port single_host_addr is dropped (not dialable)");
    assertEquals(new Relay.Address(hex("01020304"), 3001), out.get(0));
    assertEquals(new Relay.Host("a.b", 30), out.get(1));
    assertEquals(new Relay.Srv("x.io"), out.get(2));
    assertEquals(new Relay.Address(hex("000102030405060708090a0b0c0d0e0f"), 7), out.get(3));
  }

  @Test
  void singleHostAddrWithBothIpsYieldsTwoAddresses() {
    // [ [0, 3001, 1.2.3.4, ::..0f] ]
    List<Relay> out =
        Relay.decodeList(
            reader("81 84 00 19 0bb9 44 01020304 50 000102030405060708090a0b0c0d0e0f"));
    assertEquals(
        List.of(
            new Relay.Address(hex("01020304"), 3001),
            new Relay.Address(hex("000102030405060708090a0b0c0d0e0f"), 3001)),
        out);
  }

  @Test
  void consumesExactlyTheRelaysArray() {
    // [ [2, "x.io"] ] immediately followed by a sentinel uint 42 — after decoding, the reader must
    // be positioned exactly at the sentinel (the consensus decoder relies on this alignment).
    CborReader r = reader("81 82 02 64 782e696f" + "18 2a");
    List<Relay> out = Relay.decodeList(r);
    assertEquals(List.of(new Relay.Srv("x.io")), out);
    assertEquals(42, r.readUInt(), "decodeList consumed exactly the relays array, no more/less");
  }

  @Test
  void emptyRelaysArray() {
    assertTrue(Relay.decodeList(reader("80")).isEmpty());
  }

  @Test
  void unknownRelayKindIsConsumedAndIgnored() {
    // [ [5, 99], [2,"x.io"] ] — unknown discriminant 5 consumed; the SRV still decodes.
    List<Relay> out = Relay.decodeList(reader("82 82 05 18 63 82 02 64 782e696f"));
    assertEquals(List.of(new Relay.Srv("x.io")), out);
  }

  @Test
  void malformedIpv4LengthIsRejectedAtDecode() {
    // NET-5: [ [0, 3001, 5-byte ipv4, nil] ] — used to decode into a Relay.Address whose
    // wrong-length bytes threw an uncaught IllegalStateException in LedgerPeerSource.peerAddress,
    // killing the ledger-peer follow loop. Now the decode itself fails.
    assertThrows(
        CborException.class, () -> Relay.decodeList(reader("81 84 00 19 0bb9 45 0102030405 f6")));
  }

  @Test
  void malformedIpv6LengthIsRejectedAtDecode() {
    // NET-5: [ [0, 3001, nil, 5-byte ipv6] ] — same rejection for the ipv6 field.
    assertThrows(
        CborException.class, () -> Relay.decodeList(reader("81 84 00 19 0bb9 f6 45 0001020304")));
  }

  @Test
  void addressConstructorEnforcesTheLengthDomain() {
    // NET-5: fail-fast at construction, so no producer of Relay.Address can hand a wrong-length
    // IP to LedgerPeerSource.peerAddress.
    assertThrows(CborException.class, () -> new Relay.Address(hex("010203"), 3001));
    assertThrows(CborException.class, () -> new Relay.Address(hex("0102030405"), 3001));
  }

  @Test
  void stakePoolStateRelaysExtractsTheRelaysField() {
    // StakePoolState = [spsVrf(32), spsPledge, spsCost, spsMargin(tag30 [0,1]), spsAccountId(29),
    // spsOwners([]), spsRelays([[2,"x.io"]]), spsMetadata([])] — relays at index 6; the others are
    // skipped by structure. Confirms SnapshotLoader.stakePoolStateRelays' field indexing.
    String sps =
        "88" // array(8)
            + "5820"
            + "00".repeat(32) // 0 spsVrf (bstr32)
            + "00" // 1 spsPledge
            + "00" // 2 spsCost
            + "d81e820001" // 3 spsMargin = tag30 [0,1]
            + "581d"
            + "00".repeat(29) // 4 spsAccountId (reward addr, bstr29)
            + "80" // 5 spsOwners (empty set)
            + "81"
            + "82 02 64 782e696f" // 6 spsRelays = [ [2,"x.io"] ]
            + "80"; // 7 spsMetadata (SNothing = [])
    assertEquals(List.of(new Relay.Srv("x.io")), SnapshotLoader.stakePoolStateRelays(reader(sps)));
  }
}
