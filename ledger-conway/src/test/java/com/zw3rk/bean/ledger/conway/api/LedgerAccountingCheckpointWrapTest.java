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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The checkpoint framing fast paths change allocation and hashing only: {@link
 * LedgerAccountingCheckpointCodec#wrapSections} must emit byte-for-byte what {@link
 * LedgerAccountingCheckpointCodec#wrap} emitted, and the reused digest must hash exactly what a
 * fresh {@code MessageDigest} hashes.
 */
final class LedgerAccountingCheckpointWrapTest {

  private static byte[] bytes(int size, int seed) {
    // Deterministic pseudo-random bytes (an LCG): no wall clock, no I/O, same input every run.
    byte[] out = new byte[size];
    long state = seed & 0xffff_ffffL;
    for (int i = 0; i < size; i++) {
      state = state * 6364136223846793005L + 1442695040888963407L;
      out[i] = (byte) (state >>> 33);
    }
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] part : parts) {
      total = Math.addExact(total, part.length);
    }
    byte[] out = new byte[total];
    int at = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }

  @Test
  void wrapSectionsMatchesWrapForOneSection() {
    byte[][] payloads = {new byte[0], new byte[] {0x01}, bytes(100, 7), bytes(5 << 20, 13)};
    for (byte[] payload : payloads) {
      assertArrayEquals(
          LedgerAccountingCheckpointCodec.wrap(payload),
          LedgerAccountingCheckpointCodec.wrapSections(List.of(payload)),
          "single-section wrap must equal the legacy wrap for length " + payload.length);
    }
  }

  @Test
  void wrapSectionsMatchesWrapForManySections() {
    byte[] first = bytes(1000, 1);
    byte[] second = new byte[0];
    byte[] third = bytes(1 << 20, 2);
    byte[] fourth = bytes(17, 3);
    assertArrayEquals(
        LedgerAccountingCheckpointCodec.wrap(concat(first, second, third, fourth)),
        LedgerAccountingCheckpointCodec.wrapSections(List.of(first, second, third, fourth)),
        "a split payload must wrap exactly like its concatenation");
  }

  @Test
  void wrappedSectionsStillVerifyThroughUnwrap() {
    byte[] payload = bytes(10_000, 42);
    byte[] wrapped =
        LedgerAccountingCheckpointCodec.wrapSections(List.of(bytes(7, 1), payload, bytes(9, 2)));
    LedgerAccountingCheckpointCodec.Decoded decoded =
        LedgerAccountingCheckpointCodec.unwrap(wrapped);
    assertEquals(4, decoded.version());
    assertArrayEquals(concat(bytes(7, 1), payload, bytes(9, 2)), decoded.payload());
  }

  @Test
  void checkpointBytesMatchCheckpointFile(@TempDir java.nio.file.Path dir) throws Exception {
    // The in-memory checkpoint and the streamed file checkpoint must be byte-for-byte identical:
    // one wraps the pre-split sections directly, the other streams them, and both pre-size their
    // writers from the same in-memory maps.
    byte[] poolKey = new byte[32];
    Arrays.fill(poolKey, (byte) 0x11);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, poolKey),
            "CONWAY",
            new LedgerAccountingProvider.Configuration(45_000_000_000_000_000L, 20L, 432_000L, 8),
            LedgerAccountingProviderTest.rewardLedgerCheckpoint(),
            LedgerAccountingProviderTest.bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);
    byte[] inMemory = provider.checkpoint();
    java.nio.file.Path file = dir.resolve("accounting.ckpt");
    provider.checkpointTo(file);
    assertArrayEquals(inMemory, Files.readAllBytes(file));
    // And the bytes still verify through the hash-checked unwrap.
    assertEquals(
        4, LedgerAccountingCheckpointCodec.unwrap(inMemory).version(), "checkpoint format");
  }

  @Test
  void reusedDigestHashesLikeAFreshOne() {
    // SHA-256("abc"), the standard known answer: pins the thread-local digest path.
    byte[] expected =
        HexFormat.of()
            .parseHex("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    byte[] input = "abc".getBytes(StandardCharsets.US_ASCII);
    assertArrayEquals(expected, LedgerAccountingCheckpointCodec.sha256(input));
    assertArrayEquals(
        LedgerAccountingCheckpointCodec.sha256(input),
        LedgerAccountingCheckpointCodec.sha256(MemorySegment.ofArray(input)),
        "the chunked segment hash must equal the single-shot hash");
    // A second hashing on the same thread must not carry state from the first.
    assertArrayEquals(expected, LedgerAccountingCheckpointCodec.sha256(input));
    // SHA-256 of the empty input, the other standard known answer.
    assertArrayEquals(
        HexFormat.of()
            .parseHex("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        LedgerAccountingCheckpointCodec.sha256(new byte[0]));
  }
}
