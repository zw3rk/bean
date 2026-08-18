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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BEAN-AR-20260818-20 — a retained segment must not cost a file descriptor until it is read.
 *
 * <p>Every {@code Segment} opened its {@code FileChannel} in its constructor and held it for the
 * store's lifetime, and {@code ImmutableDb} constructs one per retained segment at open. Under the
 * archival default with 512 MiB segments that is one descriptor per 512 MiB of chain, permanently —
 * an EMFILE crash-loop once the count passes the process limit (256 by default on macOS, so roughly
 * 128 GiB of chain). The store could not even open.
 */
final class Regression_ar20_segment_descriptors_are_lazy {

  @Test
  void constructingASegmentDoesNotOpenADescriptor(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("seg-00000000.dat");
    Files.write(file, new byte[0]);

    long before = Segment.CHANNEL_OPENS.get();
    Segment seg = new Segment(0, file, true);
    assertFalse(
        seg.hasOpenChannel(),
        "constructing a segment must not open a descriptor — that is the EMFILE cliff");
    assertTrue(
        Segment.CHANNEL_OPENS.get() == before,
        "no descriptor may be opened before the segment is actually used");
    seg.close();
  }

  @Test
  void aSymlinkedSegmentIsStillRefusedAtConstruction(@TempDir Path dir) throws Exception {
    // The refusal must stay FAIL-FAST. Deferring it to the first read would let a store open, look
    // healthy, and only reject the redirection when something finally touched that segment.
    Path outside = dir.resolve("outside.dat");
    Files.write(outside, new byte[0]);
    Path link = dir.resolve("seg-00000000.dat");
    try {
      Files.createSymbolicLink(link, outside);
    } catch (UnsupportedOperationException | IOException unsupported) {
      org.junit.jupiter.api.Assumptions.abort("this filesystem cannot create symbolic links");
      return;
    }
    assertThrows(
        StorageException.class,
        () -> new Segment(0, link, true),
        "laziness must not defer the symlink verdict");
    assertThrows(
        StorageException.class,
        () -> new Segment(0, link),
        "and the writable open refuses it too");
  }
}
