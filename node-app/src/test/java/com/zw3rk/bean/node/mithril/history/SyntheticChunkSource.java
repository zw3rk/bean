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

import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * An {@link ImmutableChunkSource} whose "chunks" are slices of real, already-decoded blocks. Each
 * slice's sealed trio is built once by the same {@link ImmutableFileReconstructor} the runner uses
 * and served back as the "download", with a matching self-consistent digest list. Tests the
 * runner's own wiring (digest check, hash chain, cursor, resume) on real block bytes, offline.
 */
final class SyntheticChunkSource implements ImmutableChunkSource {

  private final Map<Long, ImmutableFileReconstructor.Trio> trios = new HashMap<>();
  private final Map<String, String> digests = new HashMap<>();
  int fetches;

  SyntheticChunkSource(ImmutableChunkInfo info, Map<Long, List<DecodedBlock>> blocksByChunk) {
    for (var entry : blocksByChunk.entrySet()) {
      List<ImmutableBlock> immutableBlocks = new ArrayList<>();
      for (DecodedBlock b : entry.getValue()) {
        immutableBlocks.add(b.toImmutableBlock());
      }
      ImmutableFileReconstructor.Trio trio =
          ImmutableFileReconstructor.reconstruct(immutableBlocks, info, true);
      trios.put(entry.getKey(), trio);
      String padded = "%05d".formatted(entry.getKey());
      digests.put(padded + ".chunk", sha256Hex(trio.chunk()));
      digests.put(padded + ".primary", sha256Hex(trio.primary()));
      digests.put(padded + ".secondary", sha256Hex(trio.secondary()));
    }
  }

  Map<String, String> digests() {
    return digests;
  }

  @Override
  public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
    fetches++;
    ImmutableFileReconstructor.Trio trio = trios.get(chunkNo);
    if (trio == null) {
      throw new IOException("synthetic source has no chunk " + chunkNo);
    }
    return trio;
  }

  static String sha256Hex(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
