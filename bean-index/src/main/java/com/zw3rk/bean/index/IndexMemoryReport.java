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

import java.util.List;

/**
 * A per-component memory breakdown of an index (ADR-0021). The <b>counts are exact</b> — the ground
 * truth for grounding a fix: each secondary's {@code keys} is the number of {@code HashSet}s the
 * on-heap index allocates (the RCA's dominant consumer), and {@code txBytes} is the from-genesis
 * {@code txById} driver that is ~0 in snapshot mode. The {@code bytes} per component are
 * <b>estimated</b> for the on-heap {@link InMemoryIndex} (a simple per-entry model, to be
 * cross-checked against {@code jcmd <pid> GC.class_histogram}) and <b>exact</b> mmap bytes for the
 * {@link OffHeapIndex}; {@link #exactBytes} says which.
 */
public record IndexMemoryReport(
    String mode,
    boolean exactBytes,
    long matchCount,
    long matchBytes,
    List<Secondary> secondaries,
    long txCount,
    long txBytes,
    long datumCount,
    long scriptCount,
    long metadataEntryCount,
    long assetSupplyCount) {

  /**
   * One secondary index: distinct {@code keys} (= number of HashSets on-heap), total {@code refs}.
   */
  public record Secondary(String name, long keys, long refs, long bytes) {}

  public long totalSecondaryKeys() {
    return secondaries.stream().mapToLong(Secondary::keys).sum();
  }

  public long totalSecondaryRefs() {
    return secondaries.stream().mapToLong(Secondary::refs).sum();
  }

  public long secondaryBytes() {
    return secondaries.stream().mapToLong(Secondary::bytes).sum();
  }

  public long totalBytes() {
    return matchBytes + secondaryBytes() + txBytes;
  }

  /** A readable multi-line report. */
  public String format() {
    String unit = exactBytes ? "mmap" : "~est";
    StringBuilder b = new StringBuilder();
    b.append("[index-memory] mode=").append(mode).append(" (").append(unit).append(" bytes)\n");
    b.append(
        String.format("  matches (UTxO set) : %,15d entries  %,15d B%n", matchCount, matchBytes));
    b.append("  secondary indexes  :\n");
    for (Secondary s : secondaries) {
      b.append(
          String.format(
              "    %-15s : %,13d keys  %,15d refs  %,15d B%n",
              s.name(), s.keys(), s.refs(), s.bytes()));
    }
    b.append(
        String.format(
            "    %-15s : %,13d keys  %,15d refs  %,15d B%n",
            "(total)", totalSecondaryKeys(), totalSecondaryRefs(), secondaryBytes()));
    b.append(String.format("  txById             : %,15d txs      %,15d B%n", txCount, txBytes));
    b.append(
        String.format(
            "  datums=%,d scripts=%,d metadata=%,d assetSupplies=%,d%n",
            datumCount, scriptCount, metadataEntryCount, assetSupplyCount));
    b.append(
        String.format(
            "  TOTAL %s         : %,d B (%.1f GB)%n", unit, totalBytes(), totalBytes() / 1e9));
    return b.toString();
  }
}
