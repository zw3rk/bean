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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>L2</b>): the major of the {@code protocol_version} of a pre-Conway update
 * (key 14) was read as an unsigned integer of any value, so an update naming a major no node knows
 * was decoded, tallied and written into the protocol-version slots.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: the major of a {@code ProtVer} is a
 * {@code Version} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212-215,
 * :242-245}), and {@code decCBOR} of a {@code Version} is {@code decodeVersion = decodeWord32 >>=
 * mkVersion32} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:120-121}, {@code
 * Decoding/Decoder.hs:452-453}), which fails outside {@code [MinVersion, MaxVersion]}, 0 to 13
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:59-63, :111-125}). So a
 * protocol version whose major is above 13 fails the decode of the transaction.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code BaseTypes.hs:209-212, :241-248},
 * {@code Decoding/DecCBOR.hs:109-110}, {@code Decoding/Decoder.hs:427-428}, {@code
 * Version.hs:59-63, :111-125}.
 *
 * <p>This is the part of the bound the two revisions share. They differ in the rest, and these
 * tests use no value the two read differently: the pin also caps the major by the era ({@code
 * decodeProtVer}, {@code BaseTypes.hs:254-264}, selected for key 14 at {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:474-481}: 3 in Shelley, 4 in Allegra, 5
 * in Mary, 7 in Alonzo, 9 in Babbage) and reads the minor as a {@code Word32}; the tag has no era
 * cap ({@code Shelley/PParams.hs:457-463}) and reads the minor as a {@code Natural} below decoder
 * version 12.
 */
final class Regression_l2_preconway_protocol_version_major_bound {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static ParamValue.ProtocolVersion version(String updateHex) {
    return (ParamValue.ProtocolVersion) decode(updateHex).value(14).orElseThrow();
  }

  /** Refused, and for the major: not for a vector that is malformed in some other way. */
  private static void assertMajorRefused(String updateHex) {
    CborException refusal = assertThrows(CborException.class, () -> decode(updateHex), updateHex);
    assertTrue(
        refusal.getMessage().contains("protocol version major"),
        updateHex + ": " + refusal.getMessage());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {14: [14, 0]}}: the first major that is not a {@code Version}. */
  @Test
  void aMajorAboveTheHighestVersionIsRefused() {
    assertMajorRefused("a10e820e00");
  }

  /** Any larger major, in every width of the integer, up to the largest unsigned one. */
  @Test
  void everyLargerMajorIsRefused() {
    assertMajorRefused("a10e8218ff00"); // {14: [255, 0]}
    assertMajorRefused("a10e821a0001000000"); // {14: [65536, 0]}
    assertMajorRefused("a10e821b000000010000000000"); // {14: [2^32, 0]}
    assertMajorRefused("a10e821b800000000000000000"); // {14: [2^63, 0]}: not a negative number
    assertMajorRefused("a10e821bffffffffffffffff00"); // {14: [2^64 - 1, 0]}
  }

  /** The indefinite form of the list carries the same major. */
  @Test
  void aMajorAboveTheHighestVersionInAnIndefiniteListIsRefused() {
    assertMajorRefused("a10e9f0e00ff"); // {14: [_ 14, 0]}
  }

  /** The update is refused as a whole: the transaction body carrying it does not decode. */
  @Test
  void theBodyCarryingSuchAMajorDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 44, 14: [14, 0]}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a200182c0e820e00" + "05");
    CborException refusal =
        assertThrows(CborException.class, () -> UpdateProposals.fromTxBody(body));
    assertTrue(refusal.getMessage().contains("protocol version major"), refusal.getMessage());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code {14: [13, 0]}}: the highest {@code Version} decodes, and its bytes are kept. */
  @Test
  void theHighestVersionStillDecodes() {
    ParamValue.ProtocolVersion highest = version("a10e820d00");
    assertEquals(13L, highest.major());
    assertEquals(0L, highest.minor());
    assertArrayEquals(HEX.parseHex("820d00"), highest.raw());
    // 18 0d: the same major in a one-byte argument (decodeWord32 takes every width)
    assertEquals(13L, version("a10e82180d00").major());
  }

  /** The versions of history decode as before: the lowest, and the majors an update has named. */
  @Test
  void theVersionsBelowTheBoundStillDecode() {
    assertEquals(0L, version("a10e820000").major()); // MinVersion
    for (int major = 2; major <= 9; major++) {
      ParamValue.ProtocolVersion read = version("a10e82" + String.format("%02x", major) + "00");
      assertEquals(major, read.major());
      assertEquals(0L, read.minor());
    }
  }

  /** The minor is not this bound: the largest one both revisions read still decodes. */
  @Test
  void aMinorUpToWord32StillDecodes() {
    ParamValue.ProtocolVersion read = version("a10e82081affffffff"); // {14: [8, 2^32 - 1]}
    assertEquals(8L, read.major());
    assertEquals(0xFFFF_FFFFL, read.minor());
  }

  /** A sibling key of a version within the bound is read as before. */
  @Test
  void aVersionWithinTheBoundBesideAnotherKeyStillDecodes() {
    ParamsUpdate update = decode("a20e820d000005"); // {14: [13, 0], 0: 5}
    assertEquals(Set.of(0, 14), update.fields().keySet());
    assertEquals(5L, ((ParamValue.Uint) update.value(0).orElseThrow()).value());
  }
}
