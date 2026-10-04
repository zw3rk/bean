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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * {@link ImmutableDigestCache.IntegritySidecar} (round-2 architect decision item 4, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8): the whole-region CRC32 sidecar
 * contract MW5's implementation must adopt, fail-closed. This is a format/contract test only — no
 * implementation opens a real {@code cdb-digests.bin}/{@code cdb-digests.bin.crc} pair in this
 * freeze; it pins the sidecar's own encode/decode round-trip and self-CRC32 corruption detection,
 * the same way {@code ImmutableDigestCacheFormatTest} pins {@link ImmutableDigestCache.Header} and
 * {@link ImmutableDigestCache.Trio} (a pre-existing file this workstream does not edit).
 */
final class ImmutableDigestCacheIntegritySidecarTest {

  @Test
  void roundTrips() {
    ImmutableDigestCache.IntegritySidecar s =
        new ImmutableDigestCache.IntegritySidecar(27702, 0x1234abcd);
    byte[] encoded = s.encode();
    assertEquals(s, ImmutableDigestCache.IntegritySidecar.decode(encoded));
  }

  @Test
  void encodesAsMagicVersionContiguousFrom0CrcSelfCrcExactlyTwentyEightBytes() {
    ImmutableDigestCache.IntegritySidecar s = new ImmutableDigestCache.IntegritySidecar(0, 0);
    // magic(8) + version(4) + contiguousFrom0(8) + dataRegionCrc32(4) + selfCrc32(4) = 28.
    assertEquals(8 + 4 + 8 + 4 + 4, s.encode().length);
    assertEquals(28, s.encode().length);
  }

  @Test
  void decodeRejectsBadMagic() {
    byte[] encoded = new ImmutableDigestCache.IntegritySidecar(1, 2).encode();
    byte[] corrupted = encoded.clone();
    corrupted[0] ^= 0x7F;
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableDigestCache.IntegritySidecar.decode(corrupted));
  }

  @Test
  void decodeRejectsAFlippedBodyByteViaTheSelfCrc32() {
    // Fail-closed (round-2 item 4): any single-bit corruption anywhere in the sidecar's own body
    // must be caught by its trailing self-CRC32, before the caller ever gets to compare
    // dataRegionCrc32 against a freshly recomputed value.
    byte[] encoded = new ImmutableDigestCache.IntegritySidecar(9233, 42).encode();
    byte[] corrupted = encoded.clone();
    corrupted[12] ^= 0x01; // inside the body (magic(8)+version(4) = offset 12 is contiguousFrom0)
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableDigestCache.IntegritySidecar.decode(corrupted));
  }

  @Test
  void decodeRejectsWrongLength() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ImmutableDigestCache.IntegritySidecar.decode(new byte[10]));
  }

  @Test
  void fieldsRoundTripExactly() {
    ImmutableDigestCache.IntegritySidecar s = new ImmutableDigestCache.IntegritySidecar(9233, -1);
    ImmutableDigestCache.IntegritySidecar decoded =
        ImmutableDigestCache.IntegritySidecar.decode(s.encode());
    assertEquals(9233L, decoded.contiguousFrom0());
    assertEquals(-1, decoded.dataRegionCrc32());
  }

  @Test
  void rejectsNegativeContiguousFrom0() {
    assertThrows(
        IllegalArgumentException.class, () -> new ImmutableDigestCache.IntegritySidecar(-1, 0));
  }

  /**
   * Demonstrates the fail-closed USE CASE the sidecar exists for (round-2 item 4): a reader
   * recomputes the data region's CRC32 and MUST refuse if it disagrees with the sidecar's stored
   * value — this is the caller's own comparison (not inside {@code decode}, which only checks the
   * sidecar's self-consistency), spelled out here so the contract is unambiguous.
   */
  @Test
  void aDataRegionCrcMismatchIsDetectableByTheCallerAfterASuccessfulDecode() {
    byte[] fakeDataRegion = "not actually the real cdb-digests.bin data region".getBytes();
    CRC32 crc = new CRC32();
    crc.update(fakeDataRegion);
    int actualCrc = (int) crc.getValue();

    ImmutableDigestCache.IntegritySidecar sidecar =
        new ImmutableDigestCache.IntegritySidecar(1, actualCrc + 1); // deliberately wrong
    ImmutableDigestCache.IntegritySidecar decoded =
        ImmutableDigestCache.IntegritySidecar.decode(sidecar.encode());
    // decode() itself succeeds (the sidecar file is internally well-formed) — the mismatch is only
    // visible once the caller compares against the real data region's freshly computed CRC32, which
    // an open() implementation must do and then refuse to serve any digest on disagreement.
    assertEquals(actualCrc + 1, decoded.dataRegionCrc32());
    org.junit.jupiter.api.Assertions.assertNotEquals(actualCrc, decoded.dataRegionCrc32());
  }
}
