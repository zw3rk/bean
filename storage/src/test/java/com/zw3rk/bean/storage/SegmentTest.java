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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One segment file: append / read / scan / truncated-tail / concurrency / delete. */
final class SegmentTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  @Test
  void appendsReadsAndTracksMetadata(@TempDir Path dir) {
    Segment seg = new Segment(0, dir.resolve("seg-00000.dat"));
    seg.scan();
    assertTrue(seg.isEmpty());
    seg.append(0, 100, hash(0), header(0), body(0));
    Segment.Located l1 = seg.append(1, 200, hash(1), header(1), body(1));
    assertEquals(2, seg.count());
    assertEquals(0, seg.firstBlock());
    assertEquals(1, seg.lastBlock());
    assertEquals(100, seg.firstSlot());
    assertEquals(200, seg.lastSlot());
    Segment.HeaderBody hb =
        seg.read(l1.headerOffset(), l1.headerLen(), l1.bodyOffset(), l1.bodyLen());
    assertArrayEquals(header(1), hb.header());
    assertArrayEquals(body(1), hb.body());
    seg.close();
  }

  @Test
  void batchedAppendThenSyncPersistsTheWholeBatch(@TempDir Path dir) {
    Path f = dir.resolve("seg-00000000.dat");
    Segment a = new Segment(0, f);
    a.scan();
    for (int i = 0; i < 5; i++) {
      a.append(i, 100L + i, hash(i), header(i), body(i), false); // no per-record fsync
    }
    a.sync(); // one fsync for the whole batch (the from-genesis throughput lever)
    a.close();

    Segment b = new Segment(0, f);
    assertEquals(5, b.scan().size(), "all batched records persisted");
    assertEquals(4, b.lastBlock());
    b.close();
  }

  @Test
  void scanRebuildsOnReopen(@TempDir Path dir) {
    Path f = dir.resolve("seg-00000.dat");
    Segment a = new Segment(0, f);
    a.scan();
    for (int i = 0; i < 5; i++) {
      a.append(i, 100L + i, hash(i), header(i), body(i));
    }
    a.close();

    Segment b = new Segment(0, f);
    List<Segment.Located> recs = b.scan();
    assertEquals(5, recs.size());
    assertEquals(0, b.firstBlock());
    assertEquals(4, b.lastBlock());
    Segment.Located l3 = recs.get(3);
    assertArrayEquals(
        body(3), b.read(l3.headerOffset(), l3.headerLen(), l3.bodyOffset(), l3.bodyLen()).body());
    b.close();
  }

  @Test
  void dropsAHalfWrittenTail(@TempDir Path dir) throws Exception {
    Path f = dir.resolve("seg-00000.dat");
    Segment a = new Segment(0, f);
    a.scan();
    a.append(0, 100, hash(0), header(0), body(0));
    a.append(1, 200, hash(1), header(1), body(1));
    a.close();

    long full = Files.size(f);
    try (FileChannel ch = FileChannel.open(f, StandardOpenOption.WRITE)) {
      ch.truncate(full - 2); // chop the last record mid-way
    }

    Segment b = new Segment(0, f);
    List<Segment.Located> recs = b.scan();
    assertEquals(1, recs.size(), "the half-written tail record is dropped");
    assertEquals(0, b.lastBlock());
    // appending continues past the good record, overwriting the garbage tail
    b.append(1, 200, hash(1), header(1), body(1));
    assertEquals(2, b.count());
    b.close();
  }

  @Test
  void emptyHeaderAndBody(@TempDir Path dir) {
    Segment seg = new Segment(0, dir.resolve("seg-00000.dat"));
    seg.scan();
    Segment.Located l = seg.append(7, 700, hash(7), new byte[0], new byte[0]);
    Segment.HeaderBody hb = seg.read(l.headerOffset(), l.headerLen(), l.bodyOffset(), l.bodyLen());
    assertEquals(0, hb.header().length);
    assertEquals(0, hb.body().length);
    seg.close();
  }

  @Test
  void deleteUnlinksTheFile(@TempDir Path dir) {
    Path f = dir.resolve("seg-00000.dat");
    Segment seg = new Segment(0, f);
    seg.scan();
    seg.append(0, 100, hash(0), header(0), body(0));
    seg.close();
    assertTrue(Files.exists(f));
    seg.delete();
    assertFalse(Files.exists(f));
  }

  @Test
  void servesConcurrentReadsWhileAppending(@TempDir Path dir) throws Exception {
    Segment seg = new Segment(0, dir.resolve("seg-00000.dat"));
    seg.scan();
    int n = 200;
    List<Segment.Located> published = new CopyOnWriteArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean appending = new AtomicBoolean(true);

    List<Thread> readers = new ArrayList<>();
    for (int r = 0; r < 4; r++) {
      Thread reader =
          new Thread(
              () -> {
                try {
                  while (appending.get() || !published.isEmpty()) {
                    if (published.isEmpty()) {
                      continue;
                    }
                    Segment.Located l = published.get((int) (Math.random() * published.size()));
                    Segment.HeaderBody hb =
                        seg.read(l.headerOffset(), l.headerLen(), l.bodyOffset(), l.bodyLen());
                    assertArrayEquals(
                        body((int) l.blockNo()),
                        hb.body(),
                        "a record read concurrently with appends must be intact");
                    if (!appending.get() && published.size() == n) {
                      break;
                    }
                  }
                } catch (Throwable e) {
                  failure.set(e);
                }
              });
      reader.start();
      readers.add(reader);
    }

    for (int i = 0; i < n; i++) {
      published.add(seg.append(i, 100L + i, hash(i), header(i), body(i)));
    }
    appending.set(false);
    for (Thread reader : readers) {
      reader.join();
    }
    assertNull(failure.get(), () -> "a concurrent reader failed: " + failure.get());
    assertEquals(n, seg.count());
    seg.close();
  }

  // ---- symlink hardening (STORE-01) -------------------------------------------------------------
  // The read-only open has always passed NOFOLLOW_LINKS; the WRITABLE open did not, so a symlink
  // standing where a store-owned segment belongs was followed and settle appends landed wherever it
  // pointed. Both postures must refuse it; CREATE must still create a genuinely absent segment.

  @Test
  void aSymlinkedSegmentIsRefusedByBothTheWritableAndReadOnlyOpen(@TempDir Path dir)
      throws Exception {
    Path outside = dir.resolve("outside.dat");
    Files.write(outside, new byte[0]);
    Path link = dir.resolve("seg-00000000.dat");
    try {
      Files.createSymbolicLink(link, outside);
    } catch (UnsupportedOperationException | java.io.IOException unsupported) {
      org.junit.jupiter.api.Assumptions.abort("this filesystem cannot create symbolic links");
      return;
    }
    assertThrows(
        StorageException.class,
        () -> new Segment(0, link),
        "the writable open must not follow a symlink standing in for a segment");
    assertThrows(
        StorageException.class,
        () -> new Segment(0, link, true),
        "the read-only open refuses it too (unchanged)");
  }

  @Test
  void anAbsentSegmentIsStillCreatedByTheWritableOpen(@TempDir Path dir) {
    Path fresh = dir.resolve("seg-00000001.dat");
    assertFalse(Files.exists(fresh));
    try (Segment seg = new Segment(1, fresh)) {
      seg.scan();
      seg.append(0, 100, hash(0), header(0), body(0));
      assertEquals(1, seg.count(), "NOFOLLOW_LINKS does not stop CREATE making an absent segment");
    }
    assertTrue(Files.isRegularFile(fresh, java.nio.file.LinkOption.NOFOLLOW_LINKS));
  }

  @Test
  void closeRetiresTheSegmentSoLaterReadsReturnNullWithoutReopening(@TempDir Path dir) {
    Segment seg = new Segment(0, dir.resolve("seg-00000.dat"));
    seg.scan();
    Segment.Located l = seg.append(1, 200, hash(1), header(1), body(1));
    assertArrayEquals(
        body(1), seg.read(l.headerOffset(), l.headerLen(), l.bodyOffset(), l.bodyLen()).body());
    seg.close();
    assertNull(
        seg.read(l.headerOffset(), l.headerLen(), l.bodyOffset(), l.bodyLen()),
        "a closed segment is retired: the read returns null instead of lazily reopening the"
            + " channel");
  }

  @Test
  void appendRejectsInvalidHashHeaderOrBodyLengthsAtTheDoor(@TempDir Path dir) {
    try (Segment seg = new Segment(0, dir.resolve("seg-00000.dat"))) {
      seg.scan();
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, new byte[0], header(0), body(0)),
          "empty hash rejected");
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, new byte[129], header(0), body(0)),
          "hash past MAX_HASH_LEN rejected");
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, new byte[20], header(0), body(0)),
          "a 20-byte hash is refused: the strict scan only reads 32");
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, new byte[33], header(0), body(0)),
          "a 33-byte hash is refused: the strict scan only reads 32");
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, hash(0), null, body(0)),
          "null header rejected");
      assertThrows(
          IllegalArgumentException.class,
          () -> seg.append(0, 100, hash(0), header(0), null),
          "null body rejected");
      assertEquals(0, seg.count(), "rejected appends leave the segment empty");
    }
  }
}
