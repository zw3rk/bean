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
package com.zw3rk.bean.sentry.spool;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SpoolTest {

  private static byte[] rec(int b, int n) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static List<byte[]> replay(Spool s) {
    List<byte[]> out = new ArrayList<>();
    s.replayUnacked((seq, r) -> out.add(r));
    return out;
  }

  @Test
  void appendAndReplayRoundTrips(@TempDir Path dir) {
    try (Spool s = Spool.open(dir, 4096, 1 << 20)) {
      assertEquals(0, s.append(rec(1, 10)));
      assertEquals(1, s.append(rec(2, 20)));
      assertEquals(2, s.append(rec(3, 30)));
      s.flush();
      List<byte[]> got = replay(s);
      assertEquals(3, got.size());
      assertArrayEquals(rec(1, 10), got.get(0));
      assertArrayEquals(rec(3, 30), got.get(2));
    }
  }

  @Test
  void survivesReopen(@TempDir Path dir) {
    try (Spool s = Spool.open(dir, 4096, 1 << 20)) {
      s.append(rec(7, 50));
      s.append(rec(8, 50));
      s.flush();
    }
    try (Spool s = Spool.open(dir, 4096, 1 << 20)) {
      assertEquals(2, replay(s).size());
      assertEquals(2, s.nextSeq()); // continues after the persisted records
      assertEquals(2, s.append(rec(9, 10)));
    }
  }

  @Test
  void ackReclaimsOlderSegments(@TempDir Path dir) {
    // Small segments force rotation so older segments can be deleted on ack.
    try (Spool s = Spool.open(dir, 80, 1 << 20)) {
      for (int i = 0; i < 10; i++) {
        s.append(rec(i, 40));
      }
      s.flush();
      long before = s.diskBytes();
      assertEquals(10, replay(s).size());
      s.ackThrough(7); // ack the first records
      assertTrue(s.diskBytes() < before, "acked segments should be reclaimed");
      // Only seq 8 and 9 remain unacked.
      assertEquals(2, replay(s).size());
    }
  }

  @Test
  void rotatesAcrossSegments(@TempDir Path dir) throws IOException {
    try (Spool s = Spool.open(dir, 80, 1 << 20)) {
      for (int i = 0; i < 6; i++) {
        s.append(rec(i, 40));
      }
      s.flush();
    }
    try (var stream = Files.list(dir)) {
      long segs = stream.filter(p -> p.getFileName().toString().startsWith("seg-")).count();
      assertTrue(segs >= 2, "expected multiple segments, got " + segs);
    }
  }

  @Test
  void fullThrowsThenAckMakesRoom(@TempDir Path dir) {
    try (Spool s = Spool.open(dir, 80, 200)) {
      int written = 0;
      try {
        for (int i = 0; i < 100; i++) {
          s.append(rec(i, 40));
          written++;
        }
      } catch (SpoolFullException expected) {
        // hit the cap
      }
      assertTrue(written > 0 && written < 100, "should fill then refuse");
      s.ackThrough(s.nextSeq() - 1); // ack everything written → reclaim non-active segments
      // Now there is room again.
      long seq = s.append(rec(99, 40));
      assertEquals(written, seq);
    }
  }

  @Test
  void recoversFromTornTail(@TempDir Path dir) throws IOException {
    try (Spool s = Spool.open(dir, 1 << 20, 1 << 20)) {
      s.append(rec(1, 30));
      s.append(rec(2, 30));
      s.append(rec(3, 30));
      s.flush();
    }
    // Simulate a crash mid-write: append junk (not a valid frame) to the active segment.
    Path seg;
    try (var stream = Files.list(dir)) {
      seg = stream.filter(p -> p.getFileName().toString().startsWith("seg-")).findFirst().orElseThrow();
    }
    long goodSize = Files.size(seg);
    Files.write(seg, new byte[] {0x01, 0x02, 0x03, 0x04, 0x05}, StandardOpenOption.APPEND);

    try (Spool s = Spool.open(dir, 1 << 20, 1 << 20)) {
      assertEquals(3, replay(s).size(), "torn tail must be ignored");
      assertEquals(goodSize, Files.size(seg), "torn tail must be truncated on recover");
      assertEquals(3, s.append(rec(4, 10)), "append continues cleanly after recovery");
      s.flush();
      assertEquals(4, replay(s).size());
    }
  }
}
