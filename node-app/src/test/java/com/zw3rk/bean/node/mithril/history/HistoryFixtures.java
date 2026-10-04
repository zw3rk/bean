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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The small committed real-data excerpts the MW4 tests share (plan section 8 item 9: no large
 * real-data blobs in the repo). Every excerpt is a run of whole, verbatim chunk items cut from a
 * real chain; {@code koios-oracle.txt} holds the independent Koios {@code block_txs} answers
 * (public, read-only, fetched 2026-10-05) the decoded transaction hashes are compared with.
 *
 * <ul>
 *   <li>{@code byron-3299-3340.chunk}: mainnet chunk 00000, items 3299..3340 (blocks 3299..3340;
 *       the range [3300,3315) holds exactly one transaction, 6497b33b...).
 *   <li>{@code byron-6310-6335.chunk}: mainnet chunk 00000, items 6310..6335 (range [6315,6330)
 *       holds two transactions, one in block 6316 and one in block 6327).
 *   <li>{@code shelley-209-first3.chunk}: mainnet chunk 00209, its first three Shelley blocks (tag
 *       2; 9 + 3 + 8 transactions).
 *   <li>{@code ../immutable/27201.chunk}: the preview Conway chunk the trio test already vendors.
 * </ul>
 */
final class HistoryFixtures {

  static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");
  static final ImmutableChunkInfo PREVIEW = ImmutableChunkInfo.forNetwork("preview");

  private HistoryFixtures() {}

  static byte[] resource(String path) throws IOException {
    try (InputStream in = HistoryFixtures.class.getResourceAsStream("/mithril/" + path)) {
      if (in == null) {
        throw new IOException("missing test resource: mithril/" + path);
      }
      return in.readAllBytes();
    }
  }

  static List<DecodedBlock> decode(byte[] chunkBytes, ImmutableChunkInfo info) {
    List<DecodedBlock> out = new ArrayList<>();
    for (ImmutableChunk.Block b : ImmutableChunk.blocks(chunkBytes)) {
      out.add(DecodedBlock.decode(b.raw(), info));
    }
    return out;
  }

  /** The Koios oracle: block hash (hex) to the set of its transaction hashes (hex). */
  static Map<String, Set<String>> oracle(String set) throws IOException {
    Map<String, Set<String>> out = new TreeMap<>();
    for (String line :
        new String(resource("history/koios-oracle.txt"), StandardCharsets.US_ASCII).split("\n")) {
      String[] f = line.split(" ");
      if (f.length == 3 && f[0].equals(set)) {
        out.computeIfAbsent(f[1], k -> new TreeSet<>()).add(f[2]);
      }
    }
    return out;
  }

  static Set<String> hexSet(List<byte[]> hashes) {
    Set<String> s = new TreeSet<>();
    for (byte[] h : hashes) {
      s.add(HexFormat.of().formatHex(h));
    }
    return s;
  }
}
