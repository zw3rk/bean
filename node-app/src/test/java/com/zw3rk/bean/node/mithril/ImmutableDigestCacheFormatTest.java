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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link ImmutableDigestCache} v1 format-constant round-trips (interface freeze S0): {@link
 * ImmutableDigestCache.Header} and {@link ImmutableDigestCache.Trio} each encode/decode
 * byte-for-byte, the {@code chunkNo × 96} offset formula holds, and {@link
 * ImmutableDigestCache#unavailable()} is the S0 no-op placeholder. The real {@code cdb-digests.bin}
 * reader/writer is MW5's job (plan §5 S1); nothing here opens a file.
 */
final class ImmutableDigestCacheFormatTest {

  private static byte[] digest(int fill) {
    byte[] d = new byte[ImmutableDigestCache.DIGEST_SIZE];
    java.util.Arrays.fill(d, (byte) fill);
    return d;
  }

  @Test
  void trioRecordSizeIs96Bytes() {
    // draft §7.3: "per chunk 3 × 32-B SHA-256 (chunk, primary, secondary) at offset chunkNo × 96".
    assertEquals(96, ImmutableDigestCache.CHUNK_RECORD_SIZE);
  }

  @Test
  void headerRoundTrips() {
    ImmutableDigestCache.Header h = new ImmutableDigestCache.Header(764824073, 9234);
    byte[] encoded = h.encode();
    assertEquals(ImmutableDigestCache.HEADER_SIZE, encoded.length);
    assertEquals(h, ImmutableDigestCache.Header.decode(encoded));
  }

  @Test
  void headerDecodeRejectsBadMagic() {
    byte[] encoded = new ImmutableDigestCache.Header(1, 0).encode();
    encoded[0] ^= 0x7F;
    assertThrows(IllegalArgumentException.class, () -> ImmutableDigestCache.Header.decode(encoded));
  }

  @Test
  void trioRoundTripsAndOffsetFormulaHolds() {
    ImmutableDigestCache.Trio t = new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3));
    byte[] encoded = t.encode();
    assertEquals(96, encoded.length);
    ImmutableDigestCache.Trio decoded = ImmutableDigestCache.Trio.decode(encoded);
    assertArrayEquals(t.chunk(), decoded.chunk());
    assertArrayEquals(t.primary(), decoded.primary());
    assertArrayEquals(t.secondary(), decoded.secondary());

    // The absolute file offset of chunk N's trio is HEADER_SIZE + N * CHUNK_RECORD_SIZE (the
    // draft's "chunkNo × 96" is relative to the data region right after the header).
    long chunkNo = 9233;
    long absoluteOffset =
        ImmutableDigestCache.HEADER_SIZE + chunkNo * ImmutableDigestCache.CHUNK_RECORD_SIZE;
    assertEquals(32 + 9233L * 96, absoluteOffset);
  }

  @Test
  void trioDigestAccessorMatchesKind() {
    ImmutableDigestCache.Trio t = new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3));
    assertArrayEquals(digest(1), t.digest(ImmutableDigestCache.DigestKind.CHUNK));
    assertArrayEquals(digest(2), t.digest(ImmutableDigestCache.DigestKind.PRIMARY));
    assertArrayEquals(digest(3), t.digest(ImmutableDigestCache.DigestKind.SECONDARY));
  }

  @Test
  void trioLeavesAreOrderedChunkPrimarySecondary() {
    // draft §3.3: "Order = (number, path)" — within one file number, chunk < primary < secondary.
    ImmutableDigestCache.Trio t =
        new ImmutableDigestCache.Trio(digest(0xAA), digest(0xBB), digest(0xCC));
    var leaves = t.leaves();
    assertEquals(3, leaves.size());
    String hexChunk = java.util.HexFormat.of().formatHex(digest(0xAA));
    assertArrayEquals(hexChunk.getBytes(java.nio.charset.StandardCharsets.US_ASCII), leaves.get(0));
  }

  @Test
  void trioRejectsWrongSizedDigest() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ImmutableDigestCache.Trio(new byte[10], digest(2), digest(3)));
  }

  @Test
  void trioHasValueEqualityNotReferenceEquality() {
    // REVIEW (byte[]-copy rule): two Trios built from distinct-but-equal-content digest arrays
    // must be .equals() — the record default would compare each digest by reference.
    assertEquals(
        new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3)),
        new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3)));
    assertEquals(
        new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3)).hashCode(),
        new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3)).hashCode());
  }

  @Test
  void trioDoesNotAliasTheCallersArrays() {
    byte[] chunk = digest(1);
    ImmutableDigestCache.Trio t = new ImmutableDigestCache.Trio(chunk, digest(2), digest(3));
    chunk[0] = (byte) 0xFF; // mutate the caller's array after construction
    assertArrayEquals(digest(1), t.chunk());
  }

  @Test
  void unavailableCacheReportsEmptyAndRefusesMutation() {
    ImmutableDigestCache cache = ImmutableDigestCache.unavailable();
    assertEquals(0L, cache.contiguousFrom0());
    assertEquals(Optional.empty(), cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK));
    assertThrows(
        IOException.class,
        () -> cache.append(0, new ImmutableDigestCache.Trio(digest(1), digest(2), digest(3))));
    assertThrows(RuntimeException.class, () -> cache.merkleRoot(0));
  }
}
