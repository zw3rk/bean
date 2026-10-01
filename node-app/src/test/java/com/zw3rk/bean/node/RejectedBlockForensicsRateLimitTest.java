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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS64 item 3: a block-path rejection of the SAME block hash — the shape of a wedge, where the
 * follower reconnects and re-fetches the identical rejected point forever — logs its full
 * structured line once; every later sighting logs only a short "repeated N time(s)" line. A
 * DIFFERENT block hash is never rate-limited by an unrelated one.
 */
final class RejectedBlockForensicsRateLimitTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static RejectedBlockForensics.Rejection rejection(byte[] hash) {
    return new RejectedBlockForensics.Rejection(
        "PHASE1_BASELINE", Optional.empty(), hash, 7L, "CONWAY", "input not found in UTxO");
  }

  @Test
  void countsStartAtZeroAndReachOneOnTheFirstSighting() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    byte[] hash = filled(32, 1);
    assertEquals(0, f.rejectionCount(hash));
    f.onRejected(rejection(hash));
    assertEquals(1, f.rejectionCount(hash));
  }

  @Test
  void theSameBlockHashAccumulatesAcrossRepeatedRejections() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    byte[] hash = filled(32, 2);
    f.onRejected(rejection(hash));
    f.onRejected(rejection(hash));
    f.onRejected(rejection(hash));
    assertEquals(3, f.rejectionCount(hash));
  }

  @Test
  void aDifferentBlockHashHasItsOwnIndependentCount() {
    RejectedBlockForensics f = new RejectedBlockForensics();
    byte[] a = filled(32, 3);
    byte[] b = filled(32, 4);
    f.onRejected(rejection(a));
    f.onRejected(rejection(a));
    f.onRejected(rejection(b));
    assertEquals(2, f.rejectionCount(a));
    assertEquals(1, f.rejectionCount(b));
  }

  @Test
  void formatRepeatLineNamesTheBlockCauseAndRepeatCountWithoutTheFullDetail() {
    RejectedBlockForensics.Rejection r = rejection(filled(32, 0xCD));
    String line = RejectedBlockForensics.formatRepeatLine(r, 5);
    assertTrue(line.contains("block=" + java.util.HexFormat.of().formatHex(r.blockHash())), line);
    assertTrue(line.contains("slot=7"), line);
    assertTrue(line.contains("cause=PHASE1_BASELINE"), line);
    assertTrue(line.contains("repeated 5 time(s)"), line);
    assertFalse(
        line.contains(r.detail()), "the repeat line must not repeat the full detail: " + line);
  }

  @Test
  void onlyTheFirstSightingIsSavedARetriedWedgeIsNotReSavedOrRePruned(@TempDir Path dbDir) {
    RejectedBlockForensics f = new RejectedBlockForensics(dbDir);
    byte[] hash = filled(32, 9);
    f.onRejected(rejection(hash), new byte[] {1, 2, 3}, "{}");
    f.onRejected(rejection(hash), new byte[] {4, 5, 6}, "{}"); // same block, a reconnect retry
    f.onRejected(rejection(hash), new byte[] {7, 8, 9}, "{}");

    Path dir = f.directory().orElseThrow();
    String base = "7-" + java.util.HexFormat.of().formatHex(hash);
    assertTrue(Files.exists(dir.resolve(base + ".block")));
    try {
      // Only the FIRST payload was ever written — a repeat never touches the file again.
      assertEquals(
          "\u0001\u0002\u0003",
          new String(Files.readAllBytes(dir.resolve(base + ".block")), "ISO-8859-1"));
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
    assertEquals(3, f.rejectionCount(hash), "the counter still tracks every sighting");
  }
}
