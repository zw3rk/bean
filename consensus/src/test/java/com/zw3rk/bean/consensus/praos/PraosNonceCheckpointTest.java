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
package com.zw3rk.bean.consensus.praos;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Byte and failure contracts for the settled Praos nonce checkpoint. */
final class PraosNonceCheckpointTest {

  private static final PraosNonces NONCES =
      new PraosNonces(
          new Nonce(new byte[] {1}),
          Nonce.NEUTRAL,
          new Nonce(new byte[] {2, 3}),
          Nonce.NEUTRAL,
          new Nonce(new byte[] {4}));

  @Test
  void writesExactBnp1BytesWithDeterministicallySortedCounters(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    new PraosNonceCheckpoint(
            1L, new byte[] {(byte) 0xaa, (byte) 0xbb}, 2L, NONCES, Map.of("z", 9L, "a", 7L))
        .writeTo(file);

    assertEquals(
        "424e5031"
            + "0000000000000001"
            + "00000002aabb"
            + "0000000000000002"
            + "0000000101"
            + "00000000"
            + "000000020203"
            + "00000000"
            + "0000000104"
            + "00000002"
            + "0001610000000000000007"
            + "00017a0000000000000009",
        HexFormat.of().formatHex(Files.readAllBytes(file)));
    assertFalse(Files.exists(dir.resolve("praos-nonce.tmp")), "atomic temp was renamed away");
    PraosNonceCheckpoint loaded = PraosNonceCheckpoint.readFrom(file).orElseThrow();
    assertEquals(1L, loaded.slot());
    assertArrayEquals(new byte[] {(byte) 0xaa, (byte) 0xbb}, loaded.hash());
    assertEquals(2L, loaded.epoch());
    assertEquals(NONCES, loaded.nonces());
    assertEquals(Map.of("a", 7L, "z", 9L), loaded.opcertCounters());
  }

  @Test
  void absentWrongMagicAndEveryTruncationFailSafeToEmpty(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("praos-nonce");
    assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty());

    new PraosNonceCheckpoint(1L, new byte[] {1}, 2L, NONCES, Map.of()).writeTo(file);
    byte[] valid = Files.readAllBytes(file);
    valid[0] = 0;
    Files.write(file, valid);
    assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty());

    new PraosNonceCheckpoint(1L, new byte[] {1}, 2L, NONCES, Map.of()).writeTo(file);
    valid = Files.readAllBytes(file);
    for (int length = 0; length < valid.length; length++) {
      Files.write(file, java.util.Arrays.copyOf(valid, length));
      assertTrue(PraosNonceCheckpoint.readFrom(file).isEmpty(), "truncation length " + length);
    }
  }

  @Test
  void constructorAndAccessorsDoNotShareMutableState() {
    byte[] hash = {1, 2};
    Map<String, Long> counters = new HashMap<>(Map.of("issuer", 3L));
    PraosNonceCheckpoint checkpoint = new PraosNonceCheckpoint(1L, hash, 2L, NONCES, counters);
    hash[0] = 99;
    counters.put("other", 4L);
    byte[] returned = checkpoint.hash();
    returned[0] = 88;

    assertArrayEquals(new byte[] {1, 2}, checkpoint.hash());
    assertEquals(Map.of("issuer", 3L), checkpoint.opcertCounters());
    assertThrows(
        UnsupportedOperationException.class, () -> checkpoint.opcertCounters().put("blocked", 5L));
  }

  @Test
  void defaultPathIsAlwaysScopedBelowTheSuppliedStateDirectory() {
    assertEquals(
        Path.of("/srv/bean/preprod/praos-nonce"),
        PraosNonceCheckpoint.defaultPath(Path.of("/srv/bean/preprod")));
  }
}
