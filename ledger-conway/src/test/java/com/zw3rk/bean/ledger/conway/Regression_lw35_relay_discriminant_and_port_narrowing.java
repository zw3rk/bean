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
 * Regression (review finding <b>L-W35</b>, same class): the pool-registration {@code relay} decoder
 * read both its <b>discriminant</b> and its <b>port</b> with a narrowing {@code (int) readUInt()}.
 * {@link Relay#decodeList} runs on every applied block that carries a {@code pool_registration}
 * certificate ({@code StakeDelegationCerts.decodeCertificates}) and on the snapshot's {@code
 * StakePoolState}, and its output is what P2P ledger-peer discovery dials.
 *
 * <p><b>The two aliases.</b>
 *
 * <ul>
 *   <li><b>Discriminant.</b> {@code relay} is a closed 0/1/2 sum. {@code 0x1_0000_0000} kept only
 *       its low 32 bits and dispatched as {@code single_host_addr}, so this decoder manufactured a
 *       dialable peer out of a certificate cardano-node refuses to deserialise at all: upstream
 *       reads it with {@code decodeRecordSum "StakePoolRelay"}, whose fall-through is {@code
 *       invalidKey k} and fails the decode for anything outside {@code 0..2}.
 *   <li><b>Port.</b> {@code port} is genuinely {@code uint .size 2}: cardano-ledger's {@code Port}
 *       is a {@code Word16} and its derived {@code DecCBOR} fails above 65535, so a wider value
 *       cannot reach the chain. {@code (int) readUInt()} turned {@code 0x1_0000_0000} into port
 *       <b>0</b> (a dialable entry) and {@code 0xFFFF_FFFF} into {@code -1} — which is precisely
 *       the in-band sentinel {@code readOptPort} returns for the {@code nil} arm, so an
 *       out-of-domain port silently became "this relay is not dialable".
 * </ul>
 *
 * <p><b>What is deliberately NOT changed.</b> An unknown but in-domain discriminant (say 5) stays
 * consumed-and-ignored rather than fatal. Upstream is stricter there ({@code invalidKey}), but that
 * is a separate leniency question from the aliasing this finding is about, and {@code
 * RelayDecodeTest.unknownRelayKindIsConsumedAndIgnored} pins the current behaviour.
 */
final class Regression_lw35_relay_discriminant_and_port_narrowing {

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

  // ─────────────────────────── − the aliases, red before the fix ───────────────────────────

  @Test
  void aDiscriminantAboveTheUint32DomainIsRefusedRatherThanAliasedOntoSingleHostAddr() {
    // [ [0x1_0000_0000, 3001, 1.2.3.4, nil] ] — narrowing made this a dialable 1.2.3.4:3001.
    CborException ex =
        assertThrows(
            CborException.class,
            () ->
                Relay.decodeList(
                    reader("81 84 1b0000000100000000 19 0bb9 44 01020304 f6")));
    assertTrue(
        ex.getMessage().contains("uint32"),
        "the refusal names the violated domain: " + ex.getMessage());
  }

  @Test
  void aPortAboveTheUint16DomainIsRefusedRatherThanAliasedOntoPortZero() {
    // [ [0, 0x1_0000_0000, 1.2.3.4, nil] ] — narrowing made this a dialable 1.2.3.4:0.
    CborException ex =
        assertThrows(
            CborException.class,
            () -> Relay.decodeList(reader("81 84 00 1b0000000100000000 44 01020304 f6")));
    assertTrue(
        ex.getMessage().contains("uint16"),
        "the refusal names the violated domain: " + ex.getMessage());
  }

  @Test
  void aPortAtTheTopOfTheUint32DomainIsRefusedRatherThanAliasedOntoTheNilSentinel() {
    // [ [0, 0xFFFF_FFFF, 1.2.3.4, nil] ] — narrowing produced -1, the "nil port" sentinel, so the
    // relay was silently dropped as not-dialable instead of refused.
    assertThrows(
        CborException.class,
        () -> Relay.decodeList(reader("81 84 00 1affffffff 44 01020304 f6")));
  }

  @Test
  void aSingleHostNamePortAboveTheUint16DomainIsRefusedToo() {
    // [ [1, 0x1_0000_0000, "a.b"] ] — the same readOptPort seam on the DNS arm.
    assertThrows(
        CborException.class,
        () -> Relay.decodeList(reader("81 83 01 1b0000000100000000 63 612e62")));
  }

  // ─────────────────────────── + the domain that must keep working ───────────────────────────

  @Test
  void theFullSixteenBitPortDomainStillDecodes() {
    List<Relay> out = Relay.decodeList(reader("81 84 00 19ffff 44 01020304 f6"));

    assertEquals(1, out.size());
    assertEquals(new Relay.Address(hex("01020304"), 65_535), out.get(0), "port 65535 is legal");
  }

  @Test
  void portZeroAndEachDiscriminantStillDecode() {
    List<Relay> out =
        Relay.decodeList(
            reader(
                "83"
                    + "84 00 00 44 01020304 f6"
                    + "83 01 18 1e 63 612e62"
                    + "82 02 64 782e696f"));

    assertEquals(3, out.size());
    assertEquals(new Relay.Address(hex("01020304"), 0), out.get(0));
    assertEquals(new Relay.Host("a.b", 30), out.get(1));
    assertEquals(new Relay.Srv("x.io"), out.get(2));
  }
}
