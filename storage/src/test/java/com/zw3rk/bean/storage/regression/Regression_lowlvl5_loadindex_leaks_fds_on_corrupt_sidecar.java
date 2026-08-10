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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.UnixOperatingSystemMXBean;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.SealPolicy;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for DEEP LOWLVL-5: {@code ImmutableDb.loadIndex} must close the {@code Segment}s it
 * opened before discarding them when the persisted index sidecar is corrupt.
 *
 * <p>{@code loadIndex} first opens a {@code FileChannel}-backed {@code Segment} for every id the
 * sidecar's (intact) segment-metadata section records, and only afterwards reads the entry section.
 * A corrupt entry section (short read / bad hash length) hits the recovery {@code catch}, which
 * used to {@code segments.clear()} <b>without</b> closing those channels — so each leaked one file
 * descriptor, and {@code openAndScanSegments()} then opened a <i>second</i> channel per file. The
 * fix closes each opened segment in the catch before clearing.
 *
 * <p><b>How it is measured.</b> We craft the exact "corrupt AFTER some segments were opened"
 * scenario (a valid sidecar truncated to drop only the entry section), then compare the process
 * open-fd count across the recovering open. A correctly-recovered store holds one channel per
 * segment; the leak holds a second per segment (~2x). We measure the fd count immediately after the
 * open with no intervening allocation, because a leaked (now-unreachable) {@code FileChannel} is
 * closed by its {@code Cleaner} only on GC — so measuring before any GC keeps the leak observable.
 * A true fd count needs a Unix {@code OperatingSystemMXBean}; the test skips elsewhere.
 */
final class Regression_lowlvl5_loadindex_leaks_fds_on_corrupt_sidecar {

  // Sidecar layout (ImmutableDb.writeIndex), all big-endian (DataOutputStream):
  //   int magic ("BEI2") | int version | int segCount
  //   segCount * { int id | 6 * long }              (52 bytes/segment)
  //   long firstNumber | long blockCount | long tip
  //   int entryCount | entryCount * { ... }         (the entry section)
  private static final int SIDECAR_MAGIC = 0x42454932; // "BEI2"
  private static final int SIDECAR_VERSION = 2;
  private static final int SEG_META_BYTES = 52; // int id + 6 longs
  private static final long PREFIX_BEFORE_ENTRIES = 12L + 24L; // header(12) + firstNumber/count/tip

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  @Test
  void corruptSidecarRecoveryClosesOpenedSegmentChannels(@TempDir Path dir) throws Exception {
    OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
    assumeTrue(
        osBean instanceof UnixOperatingSystemMXBean,
        "open-fd counting needs a Unix OperatingSystemMXBean");
    UnixOperatingSystemMXBean unix = (UnixOperatingSystemMXBean) osBean;

    Path store = dir.resolve("immutable");
    int blocks = 32;
    // SealPolicy(40,...) seals after every block -> one segment per block + a valid sidecar on
    // close.
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(40, 0, 0))) {
      for (int i = 0; i < blocks; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
    }

    Path idxFile = store.resolve("index");
    assertTrue(Files.exists(idxFile), "the sidecar must exist after close");

    // Truncate the sidecar to keep the header + every segment's metadata + the 3 trailing longs,
    // dropping the entry section. loadIndex opens a Segment (fd) for every recorded id (meta
    // intact)
    // and only THEN hits EOF reading the entry count -> the corrupt-recovery catch.
    byte[] head = Files.readAllBytes(idxFile);
    ByteBuffer bb = ByteBuffer.wrap(head); // big-endian by default, matching DataOutputStream
    assertEquals(SIDECAR_MAGIC, bb.getInt(0), "sidecar magic (BEI2)");
    assertEquals(SIDECAR_VERSION, bb.getInt(4), "sidecar version");
    int segCount = bb.getInt(8);
    assertEquals(blocks, segCount, "one segment per block under SealPolicy(40,...)");
    long truncateLen = PREFIX_BEFORE_ENTRIES + (long) SEG_META_BYTES * segCount;
    assertTrue(head.length > truncateLen, "the intact sidecar has an entry section to drop");
    try (FileChannel ch = FileChannel.open(idxFile, StandardOpenOption.WRITE)) {
      ch.truncate(truncateLen);
    }

    // Drop warm-up garbage so a stray reclaim cannot fire mid-measurement, then open and measure
    // IMMEDIATELY with no intervening allocation.
    System.gc();
    long before = unix.getOpenFileDescriptorCount();
    ImmutableDb reopened = new ImmutableDb(store, new SealPolicy(40, 0, 0));
    long after = unix.getOpenFileDescriptorCount();
    long delta = after - before;
    try {
      // A correctly-recovered store holds exactly one channel per segment (openAndScanSegments
      // re-opens each). The bug leaks a second channel per segment from loadIndex -> ~2x segCount.
      // Assert no extra ~segCount descriptors leaked; the slack absorbs incidental fds.
      assertTrue(
          delta <= segCount + 8L,
          "loadIndex leaked file descriptors on a corrupt sidecar: delta="
              + delta
              + " for "
              + segCount
              + " segments (expected ~"
              + segCount
              + " held by the recovered store, not ~"
              + (2 * segCount)
              + ")");
    } finally {
      reopened.close();
    }
  }
}
