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
package com.zw3rk.bean.index;

import com.zw3rk.bean.storage.IndexSegment;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * The off-heap match store (ADR-0011, Tier&nbsp;0 footprint goal): a settled snapshot of the index's
 * matches built into a {@link IndexSegment} (sorted mmap, O(log n), heap holds only offsets), keyed
 * by the 40-byte {@code (txId, ix)} output reference and valued by {@link MatchCodec}-encoded
 * matches. Reads decode byte-exactly back to the same {@link Match} the in-memory index holds — so
 * the settled portion of the index can live off-heap while a small in-memory overlay carries the
 * recent (volatile) blocks (the {@code RawUtxoStore}/{@code OverlayUtxoMap} pattern; the overlay
 * merge is the next layer).
 */
public final class SegmentMatchStore implements AutoCloseable {

  private static final int KEY_BYTES = 40; // txId(32) ‖ ix(8 BE) — same sorted key as RawUtxoStore

  private final IndexSegment segment;

  private SegmentMatchStore(IndexSegment segment) {
    this.segment = segment;
  }

  /** Build a store at {@code dir} from {@code matches} (any order), returning it open for reading. */
  public static SegmentMatchStore build(Path dir, Iterable<Match> matches) throws IOException {
    Iterator<Match> it = matches.iterator();
    Iterator<IndexSegment.Entry> entries =
        new Iterator<>() {
          @Override
          public boolean hasNext() {
            return it.hasNext();
          }

          @Override
          public IndexSegment.Entry next() {
            Match m = it.next();
            return new IndexSegment.Entry(refKey(m.ref()), MatchCodec.encode(m));
          }
        };
    return new SegmentMatchStore(IndexSegment.build(dir, entries));
  }

  /** Open an already-built store at {@code dir}. */
  public static SegmentMatchStore open(Path dir) throws IOException {
    return new SegmentMatchStore(IndexSegment.open(dir));
  }

  /** The match at {@code ref}, decoded from the off-heap segment, or empty. */
  public Optional<Match> get(OutputRef ref) {
    return segment.get(refKey(ref)).map(MatchCodec::decode);
  }

  public long size() {
    return segment.size();
  }

  /** Every stored match, decoded (a full scan in sorted-ref order) — for snapshot reload. */
  public List<Match> all() {
    List<Match> out = new ArrayList<>((int) Math.min(segment.size(), Integer.MAX_VALUE));
    for (IndexSegment.Entry e : segment.scanPrefix(new byte[0])) {
      out.add(MatchCodec.decode(e.value()));
    }
    return out;
  }

  @Override
  public void close() {
    segment.close();
  }

  /** The 40-byte sorted key: 32-byte txId followed by the output index as big-endian u64. */
  private static byte[] refKey(OutputRef ref) {
    byte[] key = new byte[KEY_BYTES];
    System.arraycopy(ref.txId(), 0, key, 0, 32);
    long ix = ref.index();
    for (int b = 0; b < 8; b++) {
      key[39 - b] = (byte) (ix >>> (8 * b));
    }
    return key;
  }
}
