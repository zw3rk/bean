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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS64 item 2: {@link RejectedBlockForensics} saves a rejected block's raw bytes + a small
 * public-data JSON sidecar under {@code <dbDir>/rejected-blocks/}, bounded by count AND by total
 * bytes (oldest first), and the JSON never carries anything beyond public chain-derived values.
 */
final class RejectedBlockForensicsSaveTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static RejectedBlockForensics.Rejection rejection(long slot, byte[] hash, String cause) {
    return new RejectedBlockForensics.Rejection(
        cause, Optional.empty(), hash, slot, "CONWAY", "some detail");
  }

  @Test
  void savesTheRawBlockAndASidecarUnderRejectedBlocksRelativeToDbDir(@TempDir Path dbDir) {
    RejectedBlockForensics f = new RejectedBlockForensics(dbDir);
    byte[] raw = {1, 2, 3, 4};
    byte[] hash = filled(32, 0xAA);
    f.onRejected(rejection(7, hash, "PHASE1_BASELINE"), raw, "{\"cause\":\"PHASE1_BASELINE\"}");

    Path dir = f.directory().orElseThrow();
    assertEquals(dbDir.resolve("rejected-blocks"), dir);
    String base = "7-" + HexFormat.of().formatHex(hash);
    assertTrue(Files.exists(dir.resolve(base + ".block")));
    assertTrue(Files.exists(dir.resolve(base + ".json")));
  }

  @Test
  void aNullRawBlockSavesNothing(@TempDir Path dbDir) {
    RejectedBlockForensics f = new RejectedBlockForensics(dbDir);
    f.onRejected(rejection(1, filled(32, 1), RejectedBlockForensics.HEADER_CAUSE), null, null);
    assertFalse(Files.exists(dbDir.resolve("rejected-blocks")), "nothing to save, nothing created");
  }

  @Test
  void theNoArgConstructorNeverSaves(@TempDir Path dbDir) {
    RejectedBlockForensics f = new RejectedBlockForensics();
    f.onRejected(rejection(1, filled(32, 1), "PHASE1_BASELINE"), new byte[] {9}, "{}");
    assertTrue(f.directory().isEmpty());
  }

  @Test
  void boundsTheSavedCountKeepingTheNewestAndDeletingOldest(@TempDir Path dbDir)
      throws IOException {
    RejectedBlockForensics f = new RejectedBlockForensics(dbDir, 2, Long.MAX_VALUE);
    for (int slot = 1; slot <= 4; slot++) {
      f.onRejected(
          rejection(slot, filled(32, slot), "PHASE1_BASELINE"), new byte[] {(byte) slot}, null);
      touchDistinctMTimes(f.directory().orElseThrow());
    }
    List<String> remaining = blockFileNames(f.directory().orElseThrow());
    assertEquals(2, remaining.size(), remaining.toString());
    // slots 3 and 4 are the newest two; 1 and 2 must be gone.
    assertTrue(remaining.stream().anyMatch(n -> n.startsWith("3-")), remaining.toString());
    assertTrue(remaining.stream().anyMatch(n -> n.startsWith("4-")), remaining.toString());
  }

  @Test
  void boundsTheTotalBytesIndependentlyOfCount(@TempDir Path dbDir) throws IOException {
    RejectedBlockForensics f = new RejectedBlockForensics(dbDir, 1_000, 10);
    f.onRejected(
        rejection(1, filled(32, 1), "PHASE1_BASELINE"), new byte[6], null); // 6 bytes, under cap
    touchDistinctMTimes(f.directory().orElseThrow());
    f.onRejected(
        rejection(2, filled(32, 2), "PHASE1_BASELINE"), new byte[6], null); // now 12 > 10 bytes
    List<String> remaining = blockFileNames(f.directory().orElseThrow());
    assertEquals(1, remaining.size(), "the byte cap evicted the oldest even though count is fine");
    assertTrue(remaining.get(0).startsWith("2-"), remaining.toString());
  }

  @Test
  void theStateJsonCarriesOnlyPublicChainDerivedFields() {
    ValidationException rejected =
        new ValidationException(
            "current_treasury_value 1 != the ledger treasury 2",
            new ConwayApplyTxErr.TreasuryValueMismatch(2L, 1L));
    RejectedBlockForensics.Rejection r = rejection(5, filled(32, 0x55), "TREASURY_VALUE");
    String json = RejectedBlockForensics.stateJsonFor(r, rejected);

    assertTrue(json.contains("\"cause\":\"TREASURY_VALUE\""), json);
    assertTrue(json.contains("\"slot\":5"), json);
    assertTrue(json.contains("\"type\":\"TreasuryValueMismatch\""), json);
    assertTrue(json.contains("\"computed\":2"), json);
    assertTrue(json.contains("\"provided\":1"), json);
    // Never a key/mnemonic/password field name, under any case.
    assertFalse(json.toLowerCase(java.util.Locale.ROOT).contains("key"));
    assertFalse(json.toLowerCase(java.util.Locale.ROOT).contains("secret"));
    assertFalse(json.toLowerCase(java.util.Locale.ROOT).contains("mnemonic"));
  }

  @Test
  void aRejectionWithNoStructuredErrorStillYieldsAValidEmptyObject() {
    RuntimeException plain = new RuntimeException("boom");
    RejectedBlockForensics.Rejection r = rejection(1, filled(32, 1), "HEADER");
    String json = RejectedBlockForensics.stateJsonFor(r, plain);
    assertTrue(json.contains("\"structuredError\":null"), json);
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static List<String> blockFileNames(Path dir) throws IOException {
    try (Stream<Path> listing = Files.list(dir)) {
      return listing
          .map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".block"))
          .sorted()
          .toList();
    }
  }

  /**
   * Successive saves within the same test can land in the same millisecond on a fast filesystem,
   * which would make the last-modified-time pruning order ambiguous. Nudge every existing file's
   * mtime back so the NEXT save is unambiguously the newest.
   */
  private static void touchDistinctMTimes(Path dir) throws IOException {
    try (Stream<Path> listing = Files.list(dir)) {
      for (Path p : listing.toList()) {
        java.nio.file.attribute.FileTime t = Files.getLastModifiedTime(p);
        Files.setLastModifiedTime(
            p, java.nio.file.attribute.FileTime.fromMillis(t.toMillis() - 1_000));
      }
    }
  }
}
