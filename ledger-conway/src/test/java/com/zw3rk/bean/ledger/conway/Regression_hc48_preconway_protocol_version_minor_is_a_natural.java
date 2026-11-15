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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (register <b>HC48</b>, both directions): the minor of a pre-Conway {@code
 * protocol_version} update (key 14) under the OWNER union rule — accept what either pinned
 * revision accepts.
 *
 * <p>A pre-Conway update is read at its era's decoder version (2 to 8), below 12.
 *
 * <ul>
 *   <li>{@code cardano-ledger-conway-1.22.1.0} (the relays): {@code ProtVer {pvMajor :: Version,
 *       pvMinor :: Natural}}, the minor read by {@code decCBOR @Natural} below decoder version 12
 *       ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:209, :241-248}), i.e.
 *       {@code decodeNatural} = {@code decodeInteger} and non-negative ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1337-1343}): any
 *       width, a bignum included; no era cap on the major ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs}, no {@code decodeProtVer}).
 *   <li>{@code a8202cd7f3} (the pin): {@code pvMinor :: Word32} ({@code BaseTypes.hs:212, :244-245})
 *       and {@code decodeProtVer} era-caps the major ({@code BaseTypes.hs:247-265}, used at {@code
 *       Shelley/PParams.hs:479}).
 * </ul>
 *
 * So a minor of {@code 2^32} must decode (the relays decode it; the register's proposed "fail
 * minors at or above 2^32" would refuse it — HC48 as filed is refuted), and a minor written as a
 * bignum must decode too: bean read it with {@code readUInt}, which refused {@code 2(h'01')}, a
 * value the relays decode as 1 and which {@code pvCanFollow} can then accept. A Natural beyond
 * {@code Word64} stays refused at decode: the relays decode it but refuse the transaction ({@code
 * PVCannotFollowPPUP}, {@code Shelley/Rules/Ppup.hs:172-178}), as no reachable current minor is
 * one below it, so the block verdict is the same.
 */
final class Regression_hc48_preconway_protocol_version_minor_is_a_natural {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamValue.ProtocolVersion version(String updateHex) {
    ParamsUpdate update = UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
    return (ParamValue.ProtocolVersion) update.value(14).orElseThrow();
  }

  private static void assertRefused(String updateHex) {
    assertThrows(
        RuntimeException.class,
        () -> UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex)),
        updateHex);
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {14: [3, 2(h'01')]}}: the relays read the bignum minor as the Natural 1. */
  @Test
  void aBignumMinorIsItsValue() {
    ParamValue.ProtocolVersion pv = version("a10e8203c24101");
    assertEquals(3L, pv.major());
    assertEquals(1L, pv.minor());
    assertArrayEquals(HEX.parseHex("8203c24101"), pv.raw());
    // 2(h'') is 0; 2(h'00000001') is 1 with leading zero bytes
    assertEquals(0L, version("a10e8203c240").minor());
    assertEquals(1L, version("a10e8203c24400000001").minor());
  }

  /** The update reaches the fold: {@code fromTxBody} of a body carrying the bignum minor. */
  @Test
  void theBodyCarryingABignumMinorDecodes() {
    // {6: [{h'aa…' (28 bytes): {14: [3, 2(h'01')]}}, 5]}
    String key = "aa".repeat(28);
    byte[] body = HEX.parseHex("a10682a1581c" + key + "a10e8203c2410105");
    Update update = UpdateProposals.fromTxBody(body).orElseThrow();
    ParamValue.ProtocolVersion pv =
        (ParamValue.ProtocolVersion) update.byGenesisKey().get(key).value(14).orElseThrow();
    assertEquals(1L, pv.minor());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code {14: [3, 2^32]}}: a Natural the relays accept; not refused (HC48 as filed). */
  @Test
  void aMinorAboveWord32Decodes() {
    assertEquals(1L << 32, version("a10e82031b0000000100000000").minor());
    assertEquals(-1L, version("a10e82031bffffffffffffffff").minor(), "2^64-1, unsigned");
  }

  /** A plain minor decodes as before. */
  @Test
  void aPlainMinorStillDecodes() {
    ParamValue.ProtocolVersion pv = version("a10e820700");
    assertEquals(7L, pv.major());
    assertEquals(0L, pv.minor());
  }

  /** Not a Natural, beyond Word64, or not an integer: refused. */
  @Test
  void aMinorThatIsNotAWord64NaturalIsRefused() {
    assertRefused("a10e820320"); // -1
    assertRefused("a10e8203c340"); // 3(h'') = -1
    assertRefused("a10e8203c249010000000000000000"); // 2^64
    assertRefused("a10e8203c25f4101ff"); // bignum over a chunked byte string
    assertRefused("a10e8203c20101"); // tag 2 over an integer
    assertRefused("a10e82034101"); // a bare byte string
  }

  /** The major cap is unchanged: 14 is above the highest version 13. */
  @Test
  void theMajorCapIsUnchanged() {
    assertRefused("a10e820e00");
    assertEquals(13L, version("a10e820d00").major());
  }
}
