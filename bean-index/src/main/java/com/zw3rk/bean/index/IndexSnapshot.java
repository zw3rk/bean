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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Persist + resume the index (ADR-0011) so it survives a restart without re-following from the
 * origin. A snapshot is the {@link SegmentMatchStore} (the matches, off-heap) plus a small CBOR
 * {@code meta.cbor} (the hash-bearing tip + per-asset supply/first-mint); {@link #load} rebuilds
 * the secondary keys from the matches and restores the tip/supply via {@link
 * InMemoryIndex#restore}.
 *
 * <p>Baseline scope: the core history (matches) + tip + supply persist. The auxiliary by-hash side
 * tables (datum/script/metadata/tx-by-id) are <b>not</b> in this snapshot — they repopulate as the
 * resumed index keeps following from the tip.
 */
public final class IndexSnapshot {

  private static final String MATCHES = "matches";
  private static final String META = "meta.cbor";

  private IndexSnapshot() {}

  /** Write a snapshot of {@code index} into {@code dir}. */
  public static void save(InMemoryIndex index, Path dir) throws IOException {
    Files.createDirectories(dir);
    SegmentMatchStore.build(dir.resolve(MATCHES), index.allMatches()).close();

    CborWriter w = new CborWriter().writeArrayHeader(3);
    IndexPoint tip = index.tip().orElse(null);
    if (tip == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeUInt(tip.slot()).writeBytes(tip.hash());
    }
    writeAssetMap(w, index.assetSupplies(), null);
    writeAssetMap(w, null, index.assetFirstMints());
    Files.write(dir.resolve(META), w.toByteArray());
  }

  /** Load a snapshot from {@code dir} into a fresh index. */
  public static InMemoryIndex load(Path dir) throws IOException {
    List<Match> matches;
    try (SegmentMatchStore store = SegmentMatchStore.open(dir.resolve(MATCHES))) {
      matches = store.all();
    }

    CborReader r = new CborReader(MemorySegment.ofArray(Files.readAllBytes(dir.resolve(META))));
    r.readArrayHeader(); // 3
    IndexPoint tip = null;
    if (r.peekMajorType() == 7) {
      r.readNull();
    } else {
      r.readArrayHeader(); // [slot, hash]
      tip = new IndexPoint(r.readUInt(), bytes(r));
    }
    Map<AssetId, BigInteger> supplies = new HashMap<>();
    long ns = r.readArrayHeader();
    for (long i = 0; i < ns; i++) {
      r.readArrayHeader(); // [policy, name, qty]
      supplies.put(new AssetId(bytes(r), bytes(r)), r.readBigInteger());
    }
    Map<AssetId, Long> firstMints = new HashMap<>();
    long nf = r.readArrayHeader();
    for (long i = 0; i < nf; i++) {
      r.readArrayHeader(); // [policy, name, slot]
      firstMints.put(new AssetId(bytes(r), bytes(r)), r.readUInt());
    }

    InMemoryIndex index = new InMemoryIndex();
    index.restore(matches, tip, supplies, firstMints);
    return index;
  }

  /**
   * Write either a BigInteger-valued ({@code supplies}) or long-valued ({@code firstMints}) map.
   */
  private static void writeAssetMap(
      CborWriter w, Map<AssetId, BigInteger> supplies, Map<AssetId, Long> firstMints) {
    if (supplies != null) {
      w.writeArrayHeader(supplies.size());
      supplies.forEach(
          (id, qty) ->
              w.writeArrayHeader(3)
                  .writeBytes(id.policyId())
                  .writeBytes(id.assetName())
                  .writeInteger(qty));
    } else {
      w.writeArrayHeader(firstMints.size());
      firstMints.forEach(
          (id, slot) ->
              w.writeArrayHeader(3)
                  .writeBytes(id.policyId())
                  .writeBytes(id.assetName())
                  .writeUInt(slot));
    }
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
